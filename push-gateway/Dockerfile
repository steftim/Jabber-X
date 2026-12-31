FROM python:3.12-slim
COPY requirements.txt /app/
RUN pip install --no-cache-dir -r /app/requirements.txt
COPY gateway.py test_gateway.py /app/
WORKDIR /app
USER nobody
CMD ["python3", "-u", "gateway.py"]
