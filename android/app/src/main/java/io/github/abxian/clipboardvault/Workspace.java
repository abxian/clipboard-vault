package io.github.abxian.clipboardvault;

import android.util.JsonReader;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

final class Workspace {
    static final int MAX_TEXT_BYTES = 64 * 1024;
    final String origin;
    private final String token;

    record Clip(String text, String device, double lastCopied, boolean pinned) {}
    record Draft(UUID id, String text) {}

    Workspace(String origin, String token) throws Exception {
        URI parsed = new URI(origin.trim());
        boolean localTest = BuildConfig.DEBUG && "http".equalsIgnoreCase(parsed.getScheme())
                && "10.0.2.2".equals(parsed.getHost());
        if ((!localTest && !"https".equalsIgnoreCase(parsed.getScheme()))
                || parsed.getHost() == null || parsed.getUserInfo() != null
                || parsed.getQuery() != null || parsed.getFragment() != null
                || !(parsed.getPath().isEmpty() || "/".equals(parsed.getPath()))
                || parsed.getPort() == 0 || parsed.getPort() > 65535) {
            throw new IllegalArgumentException("请输入以 https:// 开头的工作区地址，可包含端口。");
        }
        if (!token.trim().matches("[A-Za-z0-9_-]{20,128}")) {
            throw new IllegalArgumentException("请输入网页生成的设备令牌。");
        }
        this.origin = new URI(localTest ? "http" : "https", null, parsed.getHost(),
                parsed.getPort(), null, null, null).toASCIIString();
        this.token = token.trim();
    }

    String token() { return token; }

    List<Clip> clips() throws IOException, JSONException {
        return request(null, stream -> {
            ArrayList<Clip> clips = new ArrayList<>();
            try (JsonReader reader = new JsonReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
                reader.beginArray();
                while (reader.hasNext()) {
                    if (clips.size() >= 400) throw new ApiError("历史数据超过客户端读取上限。");
                    String text = "";
                    String device = "";
                    double created = 0;
                    double recent = Double.NaN;
                    boolean pinned = false;
                    reader.beginObject();
                    while (reader.hasNext()) {
                        switch (reader.nextName()) {
                            case "text" -> text = reader.nextString();
                            case "device" -> device = reader.nextString();
                            case "created" -> created = reader.nextDouble();
                            case "lastCopied" -> recent = reader.nextDouble();
                            case "pinned" -> pinned = reader.nextBoolean();
                            default -> reader.skipValue();
                        }
                    }
                    reader.endObject();
                    clips.add(new Clip(text, device, Double.isNaN(recent) ? created : recent, pinned));
                }
                reader.endArray();
            }
            return clips;
        });
    }

    boolean send(Draft draft) throws IOException, JSONException {
        JSONObject body = new JSONObject().put("id", draft.id().toString()).put("text", draft.text());
        return request(body, stream -> {
            ByteArrayOutputStream result = new ByteArrayOutputStream();
            byte[] buffer = new byte[1024];
            int count;
            while ((count = stream.read(buffer)) != -1) {
                if (result.size() + count > 4096) throw new ApiError("工作区响应格式有误。");
                result.write(buffer, 0, count);
            }
            return new JSONObject(result.toString(StandardCharsets.UTF_8.name())).optBoolean("merged");
        });
    }

    private <T> T request(JSONObject body, Response<T> response) throws IOException, JSONException {
        HttpURLConnection connection = (HttpURLConnection) URI.create(origin + "/api/clips").toURL().openConnection();
        try {
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(8_000);
            connection.setReadTimeout(12_000);
            connection.setRequestProperty("Authorization", "Bearer " + token);
            connection.setRequestProperty("Accept", "application/json");
            if (body != null) {
                byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
                connection.setRequestMethod("POST");
                connection.setDoOutput(true);
                connection.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                connection.setFixedLengthStreamingMode(bytes.length);
                try (OutputStream output = connection.getOutputStream()) {
                    output.write(bytes);
                }
            }
            int status = connection.getResponseCode();
            if (status == 401) throw new ApiError("连接令牌无效或已撤销，请重新连接。");
            if (status == 413) throw new ApiError("文本超过 64 KiB 上限。");
            if (status < 200 || status >= 300) throw new ApiError("工作区请求失败（HTTP " + status + "）。");
            try (InputStream stream = connection.getInputStream()) {
                return response.read(stream);
            }
        } finally {
            connection.disconnect();
        }
    }

    private interface Response<T> {
        T read(InputStream stream) throws IOException, JSONException;
    }

    static final class ApiError extends IOException {
        ApiError(String message) { super(message); }
    }
}
