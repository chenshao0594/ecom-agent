FROM python:3.13-slim
WORKDIR /app
COPY server.py actions.py ./
RUN mkdir /state && chown 10001 /state
USER 10001
ENTRYPOINT ["python","server.py"]
