FROM python:3.12-slim
RUN pip install --no-cache-dir kafka-python==2.2.15 psycopg[binary]==3.2.13
WORKDIR /fixture
COPY fixture.py /fixture/fixture.py
USER 65534:65534
ENTRYPOINT ["python", "/fixture/fixture.py"]
