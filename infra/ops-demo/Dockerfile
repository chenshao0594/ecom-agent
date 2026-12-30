FROM python:3.13-slim
WORKDIR /app
COPY receiver.py .
RUN mkdir /state && chown 10001 /state
USER 10001
ENTRYPOINT ["python","receiver.py"]
