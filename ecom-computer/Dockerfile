FROM mcr.microsoft.com/playwright/python:v1.57.0-noble
RUN apt-get update && apt-get install -y --no-install-recommends x11vnc xauth xvfb fonts-noto-cjk \
    && rm -rf /var/lib/apt/lists/*
WORKDIR /app
COPY requirements.txt .
RUN pip install --no-cache-dir -r requirements.txt
COPY *.py *.html ./
COPY catalog catalog
USER pwuser
CMD ["uvicorn","main:app","--host","0.0.0.0","--port","8102","--no-access-log"]
