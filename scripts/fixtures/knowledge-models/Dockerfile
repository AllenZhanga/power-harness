FROM python:3.12-slim
ENV PIP_DISABLE_PIP_VERSION_CHECK=1 OMP_NUM_THREADS=4 TOKENIZERS_PARALLELISM=false
RUN pip install --no-cache-dir torch==2.8.0 --index-url https://download.pytorch.org/whl/cpu && pip install --no-cache-dir transformers==4.57.3 fastapi==0.124.0 uvicorn==0.38.0
COPY server.py /app/server.py
WORKDIR /app
CMD ["uvicorn","server:app","--host","0.0.0.0","--port","8000"]
