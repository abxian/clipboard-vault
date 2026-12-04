"""Private, single-workspace clipboard history."""
import argparse
import hashlib
import hmac
import json
import os
import secrets
import sqlite3
import time
from contextlib import contextmanager
from pathlib import Path
from uuid import UUID

from cryptography.fernet import Fernet
from flask import Flask, abort, g, jsonify, render_template, request, session

DATA = Path(os.environ.get("CLIP_DATA", "data")).resolve()
ORIGIN = os.environ.get("CLIP_ORIGIN", "http://127.0.0.1:18792").rstrip("/")
LIMIT = 64 * 1024
RETENTION = 7 * 86400


def digest(value):
    return hashlib.sha256(value.encode()).hexdigest()


def initialize():
    DATA.mkdir(mode=0o700, parents=True, exist_ok=True)
    password = secrets.token_urlsafe(24)
    config = {
        "password_hash": digest(password),
        "session_key": secrets.token_hex(32),
        "content_key": Fernet.generate_key().decode(),
    }
    with os.fdopen(os.open(DATA / "settings.json", os.O_WRONLY | os.O_CREAT | os.O_EXCL,
                          0o600), "w") as stream:
        json.dump(config, stream)
    print(password)


@contextmanager
def database():
    connection = sqlite3.connect(DATA / "clipboard.sqlite", timeout=5)
    connection.row_factory = sqlite3.Row
    try:
        with connection:
            yield connection
    finally:
        connection.close()


def migrate_history(db, fingerprint, decrypt):
    db.execute("BEGIN IMMEDIATE")
    columns = {row["name"] for row in db.execute("PRAGMA table_info(clips)")}
    if "fingerprint" not in columns:
        db.execute("ALTER TABLE clips ADD COLUMN fingerprint TEXT")
        db.execute("ALTER TABLE clips ADD COLUMN last_copied INTEGER")
    db.execute("CREATE UNIQUE INDEX IF NOT EXISTS clips_fingerprint ON clips(fingerprint)")
    db.execute("CREATE INDEX IF NOT EXISTS clips_recent ON clips(last_copied)")
    last = db.execute("SELECT COALESCE(MAX(last_copied),0) FROM clips").fetchone()[0]
    for row in db.execute("SELECT * FROM clips WHERE fingerprint IS NULL ORDER BY seq").fetchall():
        key = fingerprint(decrypt(row["content"]))
        last = max(last + 1, row["created"] * 1000)
        original = db.execute("SELECT id FROM clips WHERE fingerprint=?", (key,)).fetchone()
        if original:
            db.execute("UPDATE clips SET last_copied=?, device=?, pinned=MAX(pinned,?) WHERE id=?",
                       (last, row["device"], row["pinned"], original["id"]))
            db.execute("DELETE FROM clips WHERE id=?", (row["id"],))
        else:
            db.execute("UPDATE clips SET fingerprint=?, last_copied=? WHERE id=?",
                       (key, last, row["id"]))


def create_app():
    config = json.loads((DATA / "settings.json").read_text())
    cipher = Fernet(config["content_key"].encode())
    fingerprint_key = hmac.digest(config["content_key"].encode(), b"clipboard deduplication v1", "sha256")

    def fingerprint(payload):
        return hmac.new(fingerprint_key, payload, "sha256").hexdigest()

    app = Flask(__name__)
    app.config.update(
        SECRET_KEY=config["session_key"],
        SESSION_COOKIE_SECURE=ORIGIN.startswith("https://"),
        SESSION_COOKIE_HTTPONLY=True,
        SESSION_COOKIE_SAMESITE="Strict",
        PERMANENT_SESSION_LIFETIME=12 * 3600,
        MAX_CONTENT_LENGTH=LIMIT * 6 + 2048,
    )
    with database() as db:
        db.executescript("""
            CREATE TABLE IF NOT EXISTS devices (
              id TEXT PRIMARY KEY, label TEXT NOT NULL, key_hash TEXT UNIQUE NOT NULL
            );
            CREATE TABLE IF NOT EXISTS clips (
              seq INTEGER PRIMARY KEY AUTOINCREMENT, id TEXT UNIQUE NOT NULL,
              content BLOB NOT NULL, device TEXT NOT NULL, created INTEGER NOT NULL,
              pinned INTEGER NOT NULL DEFAULT 0
            );
            CREATE TABLE IF NOT EXISTS receipts (
              device_id TEXT NOT NULL, id TEXT NOT NULL, accepted INTEGER NOT NULL,
              PRIMARY KEY (device_id, id)
            );
            CREATE TABLE IF NOT EXISTS receipt_results (
              device_id TEXT NOT NULL, id TEXT NOT NULL, clip_id TEXT NOT NULL, merged INTEGER NOT NULL,
              PRIMARY KEY (device_id, id)
            );
        """)
        migrate_history(db, fingerprint, cipher.decrypt)

    def prune(db):
        now = int(time.time())
        db.execute("DELETE FROM clips WHERE pinned=0 AND last_copied < ?", ((now - RETENTION) * 1000,))
        db.execute("""DELETE FROM clips WHERE pinned=0 AND seq IN
                     (SELECT seq FROM clips WHERE pinned=0 ORDER BY last_copied DESC LIMIT -1 OFFSET 300)""")
        db.execute("""DELETE FROM receipt_results WHERE (device_id,id) IN
                     (SELECT device_id,id FROM receipts WHERE accepted < ?)""", (now - 30 * 86400,))
        db.execute("DELETE FROM receipts WHERE accepted < ?", (now - 30 * 86400,))

    @app.before_request
    def authenticate():
        if request.method in {"POST", "PATCH", "DELETE"}:
            # All browser writes must originate in this workspace.
            if request.headers.get("Origin", ORIGIN) != ORIGIN:
                abort(403)
        if not request.path.startswith("/api/") or request.path == "/api/login":
            return
        authorization = request.headers.get("Authorization", "")
        if authorization.startswith("Bearer ") and 7 < len(authorization) <= 128:
            with database() as db:
                g.device = db.execute(
                    "SELECT id, label FROM devices WHERE key_hash=?",
                    (digest(authorization[7:]),),
                ).fetchone()
            if g.device and request.path == "/api/clips" and request.method in {"GET", "POST"}:
                return
            abort(401)
        if not session.get("logged_in"):
            abort(401)
        if request.method != "GET" and request.headers.get("Origin") != ORIGIN:
            abort(403)

    @app.after_request
    def headers(response):
        response.headers["Cache-Control"] = "no-store"
        response.headers["X-Content-Type-Options"] = "nosniff"
        response.headers["Referrer-Policy"] = "no-referrer"
        response.headers["Content-Security-Policy"] = (
            "default-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'self'"
        )
        return response

    @app.errorhandler(400)
    @app.errorhandler(401)
    @app.errorhandler(403)
    @app.errorhandler(404)
    @app.errorhandler(409)
    @app.errorhandler(413)
    @app.errorhandler(415)
    @app.errorhandler(429)
    def handle_error(error):
        return jsonify(error=error.name), error.code

    def json_object():
        value = request.get_json()
        if not isinstance(value, dict):
            abort(400)
        return value

    @app.get("/")
    def index():
        return render_template("index.html", authenticated=session.get("logged_in", False))

    @app.get("/healthz")
    def health():
        return {"status": "ok"}

    @app.post("/api/login")
    def login():
        if request.headers.get("Origin") != ORIGIN:
            abort(403)
        password = json_object().get("password")
        if not isinstance(password, str) or len(password) > 128:
            abort(400)
        if not secrets.compare_digest(digest(password), config["password_hash"]):
            abort(401)
        session.clear()
        session.permanent = True
        session["logged_in"] = True
        return "", 204

    @app.post("/api/logout")
    def logout():
        session.clear()
        return "", 204

    @app.route("/api/devices", methods=["GET", "POST"])
    def devices():
        with database() as db:
            if request.method == "GET":
                return jsonify([dict(row) for row in db.execute("SELECT id,label FROM devices ORDER BY label")])
            label = json_object().get("label")
            if not isinstance(label, str) or not 1 <= len(label.strip()) <= 60:
                abort(400)
            db.execute("BEGIN IMMEDIATE")
            if db.execute("SELECT count(*) FROM devices").fetchone()[0] >= 32:
                abort(409)
            key = secrets.token_urlsafe(32)
            db.execute("INSERT INTO devices VALUES (?,?,?)", (secrets.token_hex(16), label.strip(), digest(key)))
        return jsonify(token=key), 201

    @app.delete("/api/devices/<key_id>")
    def revoke(key_id):
        with database() as db:
            db.execute("DELETE FROM devices WHERE id=?", (key_id,))
        return "", 204

    @app.route("/api/clips", methods=["GET", "POST"])
    def clips():
        device = getattr(g, "device", None)
        with database() as db:
            prune(db)
            if request.method == "GET":
                rows = db.execute("SELECT * FROM clips ORDER BY last_copied DESC").fetchall()
                return jsonify([
                    {
                        "id": row["id"], "text": cipher.decrypt(row["content"]).decode(),
                        "device": row["device"], "created": row["created"], "pinned": bool(row["pinned"]),
                        "lastCopied": row["last_copied"] / 1000,
                    }
                    for row in rows
                ])

            data = json_object()
            text = data.get("text")
            if not isinstance(text, str) or not text.strip():
                abort(400)
            try:
                payload = text.encode()
                clip_id = str(UUID(data.get("id", "")))
            except (UnicodeError, AttributeError, TypeError, ValueError):
                abort(400)
            if len(payload) > LIMIT:
                abort(413)
            now = int(time.time())
            device_id, label = (device["id"], device["label"]) if device else ("web", "网页")
            inserted = db.execute("INSERT OR IGNORE INTO receipts VALUES (?,?,?)",
                                  (device_id, clip_id, now)).rowcount
            if not inserted:
                result = db.execute("SELECT clip_id,merged FROM receipt_results WHERE device_id=? AND id=?",
                                    (device_id, clip_id)).fetchone()
                return jsonify(id=result["clip_id"] if result else clip_id,
                               merged=bool(result and result["merged"]))
            key = fingerprint(payload)
            original = db.execute("SELECT id FROM clips WHERE fingerprint=?", (key,)).fetchone()
            last = db.execute("SELECT COALESCE(MAX(last_copied),0) FROM clips").fetchone()[0]
            last_copied = max(time.time_ns() // 1_000_000, last + 1)
            canonical_id = original["id"] if original else clip_id
            if canonical_id != clip_id and db.execute("SELECT 1 FROM clips WHERE id=?", (clip_id,)).fetchone():
                abort(409)
            if original:
                db.execute("UPDATE clips SET last_copied=?, device=? WHERE id=?",
                           (last_copied, label, canonical_id))
            else:
                try:
                    db.execute("""INSERT INTO clips (id,content,device,created,fingerprint,last_copied)
                               VALUES (?,?,?,?,?,?)""",
                               (clip_id, cipher.encrypt(payload), label, now, key, last_copied))
                except sqlite3.IntegrityError:
                    abort(409)
            db.execute("INSERT INTO receipt_results VALUES (?,?,?,?)",
                       (device_id, clip_id, canonical_id, int(original is not None)))
            prune(db)
            return jsonify(id=canonical_id, merged=original is not None), 200 if original else 201

    @app.route("/api/clips/<clip_id>", methods=["PATCH", "DELETE"])
    def edit(clip_id):
        with database() as db:
            if request.method == "DELETE":
                db.execute("DELETE FROM clips WHERE id=?", (clip_id,))
            else:
                pinned = json_object().get("pinned")
                if type(pinned) is not bool:
                    abort(400)
                db.execute("BEGIN IMMEDIATE")
                if pinned and db.execute("SELECT count(*) FROM clips WHERE pinned=1 AND id<>?",
                                         (clip_id,)).fetchone()[0] >= 100:
                    abort(409)
                if not db.execute("UPDATE clips SET pinned=? WHERE id=?", (pinned, clip_id)).rowcount:
                    abort(404)
        return "", 204

    @app.cli.command("prune")
    def prune_command():
        with database() as db:
            prune(db)

    return app


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("command", choices=["init", "serve"])
    if parser.parse_args().command == "init":
        initialize()
    else:
        from waitress import serve

        os.umask(0o077)
        serve(create_app(), host=os.environ.get("CLIP_BIND", "127.0.0.1"),
              port=int(os.environ.get("CLIP_PORT", "18792")), expose_tracebacks=False,
              max_request_body_size=LIMIT * 6 + 2048)
