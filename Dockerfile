FROM python:3.13-slim
WORKDIR /app
ENV PYTHONUNBUFFERED=1 PYTHONDONTWRITEBYTECODE=1 CLIP_DATA=/data CLIP_BIND=0.0.0.0
COPY server/requirements.txt /app/requirements.txt
RUN pip install --no-cache-dir -r requirements.txt
COPY server/app.py /app/
COPY server/templates /app/templates/
COPY server/static /app/static/
USER 10001:10001
ENTRYPOINT ["python", "/app/app.py"]
CMD ["serve"]
