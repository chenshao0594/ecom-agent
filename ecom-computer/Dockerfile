FROM mcr.microsoft.com/playwright/python:v1.57.0-noble
WORKDIR /app
COPY requirements.txt .
RUN pip install --no-cache-dir -r requirements.txt
COPY main.py .
COPY catalog catalog
USER pwuser
CMD ["uvicorn","main:app","--host","0.0.0.0","--port","8102","--no-access-log"]
