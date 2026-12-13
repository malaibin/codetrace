FROM python:3.12-slim
WORKDIR /app
ARG PIP_INDEX_URL=https://mirrors.aliyun.com/pypi/simple
COPY requirements.txt .
RUN pip install --no-cache-dir -i "${PIP_INDEX_URL}" --retries 6 --timeout 120 -r requirements.txt
CMD ["python","-B","-m","uvicorn","main:app","--host","0.0.0.0","--port","8000","--no-access-log"]
