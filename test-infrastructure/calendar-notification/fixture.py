import datetime as dt
import json
import sys
import time
import urllib.request
import uuid
from http.server import BaseHTTPRequestHandler, HTTPServer

import psycopg
from kafka import KafkaConsumer, KafkaProducer, TopicPartition
from kafka.admin import KafkaAdminClient, NewTopic

ACCOUNT = str(uuid.UUID('12345678-1234-4234-8234-123456789abc'))
TOKEN = 'fixture-access-token'
WORKLOAD = 'fixture-workload-token'
TITLE = 'private-calendar-title-435'
DESCRIPTION = 'private-calendar-description-435'
TOPIC = 'lifeos.notification.requested.v2'
DLT = TOPIC + '.DLT'
GROUP = 'fixture-notification'
STATE = '/state/outage.json'


def now():
    return dt.datetime.now(dt.timezone.utc)


def iso(value):
    return value.isoformat().replace('+00:00', 'Z')


def wait(label, operation, timeout=120):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        try:
            result = operation()
            if result:
                return result
        except (OSError, psycopg.OperationalError):
            pass
        time.sleep(1)
    raise AssertionError(f'timed out: {label}')


class Identity(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def respond(self, data):
        payload = json.dumps(data).encode()
        self.send_response(200)
        self.send_header('Content-Type', 'application/json')
        self.send_header('Content-Length', str(len(payload)))
        self.end_headers()
        self.wfile.write(payload)

    def do_GET(self):
        if self.path != '/api/v1/auth/validate' or self.headers.get('Authorization') != 'Bearer ' + TOKEN:
            self.send_error(403)
            return
        self.respond({'accountId': ACCOUNT, 'sessionId': '12345678-1234-4234-8234-123456789abd',
                      'authenticationMethod': 'PASSWORD', 'accessTokenProof': 'a' * 64})

    def do_POST(self):
        if self.path != '/api/v1/internal/authorization/decisions' or self.headers.get('X-LifeOS-Workload-Token') != WORKLOAD:
            self.send_error(403)
            return
        self.rfile.read(int(self.headers['Content-Length']))
        self.respond({'outcome': 'ALLOW', 'reasonCode': 'ALLOWED', 'policyVersion': 'v2',
                      'expiresAt': iso(now() + dt.timedelta(minutes=5))})


def query(database, sql, params=()):
    with psycopg.connect(host=database + '-db', dbname='fixture', user='fixture',
                         password='fixture-database-password', connect_timeout=3,
                         options='-c default_transaction_read_only=on') as conn:
        with conn.cursor() as cursor:
            cursor.execute(sql, params)
            return cursor.fetchall()


def request(method, path, body=None, correlation=None):
    headers = {'Authorization': 'Bearer ' + TOKEN, 'X-Correlation-ID': correlation or str(uuid.uuid4())}
    data = None
    if body is not None:
        headers.update({'Content-Type': 'application/json', 'Idempotency-Key': str(uuid.uuid4())})
        data = json.dumps(body).encode()
    req = urllib.request.Request('http://calendar:8085' + path, data=data, headers=headers, method=method)
    with urllib.request.urlopen(req, timeout=10) as response:
        assert response.status in (200, 201), 'Calendar HTTP status'
        return json.load(response)


def create(offset_seconds, reminder=True):
    start = now().replace(microsecond=0) + dt.timedelta(seconds=offset_seconds)
    correlation = str(uuid.uuid4())
    body = {'title': TITLE, 'description': DESCRIPTION, 'startAt': iso(start),
            'endAt': iso(start + dt.timedelta(hours=1)), 'timeZone': 'America/Chicago',
            'reminders': [{'minutesBefore': 15, 'requestedChannels': ['REALTIME']}] if reminder else []}
    result = request('POST', '/api/v1/calendar/events', body, correlation)
    return {'event': result['id'], 'start': iso(start), 'correlation': correlation}


def reminder(event):
    rows = query('calendar', 'SELECT id, notification_event_id, state FROM calendar_reminder WHERE event_id=%s', (event,))
    return rows[0] if rows else None


def outbox(event):
    rows = query('calendar', '''SELECT id, state, attempt_count, available_at, payload_json,
        headers_json, partition_key, last_error_code, created_at
        FROM calendar_outbox_event WHERE aggregate_id=%s''', (event,))
    return rows[0] if rows else None


def durable(event_id):
    return query('notification', '''SELECT i.event_id, i.state, n.id, n.source_event_id, n.correlation_id,
        n.event_time_zone, n.expires_at, d.id, d.channel FROM notification_inbox_event i
        JOIN notification_record n ON n.id=i.notification_id
        JOIN notification_delivery d ON d.notification_id=n.id WHERE i.event_id=%s''', (event_id,))


def observer():
    return KafkaConsumer(bootstrap_servers='kafka:29092', group_id=None, auto_offset_reset='earliest',
                         enable_auto_commit=False, consumer_timeout_ms=1500, request_timeout_ms=5000,
                         api_version_auto_timeout_ms=5000)


def record_for(event_id):
    consumer = observer()
    try:
        consumer.subscribe([TOPIC])
        deadline = time.monotonic() + 45
        while time.monotonic() < deadline:
            for records in consumer.poll(timeout_ms=1000).values():
                for record in records:
                    if json.loads(record.value)['id'] == str(event_id):
                        return record
        raise AssertionError('broker record not observed')
    finally:
        consumer.close()


def verify(fact):
    rem = wait('outboxed reminder', lambda: (r if (r := reminder(fact['event'])) and r[2] == 'OUTBOXED' else None))
    row = wait('published outbox', lambda: (o if (o := outbox(fact['event'])) and o[1] == 'PUBLISHED' else None))
    record = record_for(rem[1])
    event = json.loads(record.value)
    data = event['data']
    headers = {k: v.decode() for k, v in record.headers}
    assert record.key.decode() == ACCOUNT == row[6]
    assert str(rem[1]) == str(row[0]) == event['id'] == data['notificationId']
    assert row[4].encode() == record.value and json.loads(row[5]) == headers
    assert event['type'] == 'com.lifeos.notification.requested.v2'
    assert event['source'] == 'urn:lifeos:calendar-service'
    assert event['subject'] == 'notification/' + event['id']
    assert event['correlationId'] == fact['correlation'] == headers['correlationid']
    assert headers['ce_id'] == event['id'] and headers['ce_type'] == event['type'] and headers['ce_source'] == event['source']
    assert data['recipientAccountId'] == ACCOUNT and data['eventTimeZone'] == 'America/Chicago'
    assert dt.datetime.fromisoformat(data['expiresAt'].replace('Z', '+00:00')) == dt.datetime.fromisoformat(fact['start'].replace('Z', '+00:00'))
    assert data['title'] == 'Calendar reminder' and data['body'] == 'An upcoming calendar event is starting soon.'
    assert data['actionUri'] == 'lifeos://calendar/events/' + fact['event']
    assert data['requestedChannels'] == ['REALTIME']
    wire = record.key + record.value + b''.join(k.encode() + v for k, v in record.headers)
    for secret in (TITLE, DESCRIPTION, TOKEN, WORKLOAD, 'a' * 64, 'fixture-database-password',
                   'fixture-calendar-idempotency-secret', 'fixture-calendar-audit-secret',
                   'fixture-notification-idempotency-secret', 'fixture-notification-workload-token',
                   'AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA='):
        assert secret.encode() not in wire, 'private fixture value leaked'
    rows = wait('notification committed', lambda: durable(rem[1]))
    assert len(rows) == 1 and rows[0][1] == 'PROCESSED' and str(rows[0][3]) == event['id']
    assert str(rows[0][4]) == fact['correlation'] and rows[0][5] == 'America/Chicago'
    assert rows[0][6] == dt.datetime.fromisoformat(fact['start'].replace('Z', '+00:00')) and rows[0][8] == 'REALTIME'
    partition = TopicPartition(TOPIC, record.partition)
    dead_letter_partition = TopicPartition(DLT, record.partition)
    consumer = KafkaConsumer(bootstrap_servers='kafka:29092', group_id=GROUP, enable_auto_commit=False,
                             request_timeout_ms=15000, api_version_auto_timeout_ms=5000)
    try:
        dead_letter_end = consumer.end_offsets([dead_letter_partition])[dead_letter_partition]
        producer = KafkaProducer(bootstrap_servers='kafka:29092', request_timeout_ms=5000, max_block_ms=5000)
        try:
            metadata = producer.send(TOPIC, partition=record.partition, key=record.key,
                                     value=record.value, headers=record.headers).get(timeout=15)
        finally:
            producer.close(timeout=5)
        wait('replay offset committed', lambda: (offset if (offset := consumer.committed(partition)) is not None and offset > metadata.offset else None))
        assert durable(rem[1]) == rows, 'replay changed durable identities or work set'
        # Notification publishes rejected records to the matching DLT partition before committing.
        assert consumer.end_offsets([dead_letter_partition])[dead_letter_partition] == dead_letter_end, 'replay reached the V2 dead-letter topic'
    finally:
        consumer.close()
    print('verified broker event, committed work and replay without dead-lettering', flush=True)


def initialize():
    admin = KafkaAdminClient(bootstrap_servers='kafka:29092', request_timeout_ms=10000)
    try:
        topics = ['lifeos.notification.requested.v1', 'lifeos.notification.requested.v1.DLT', TOPIC, DLT, 'lifeos.notification.delivery-status.v1']
        admin.create_topics([NewTopic(t, 3, 1) for t in topics])
    finally:
        admin.close()


def main():
    phase = sys.argv[1]
    if phase == 'identity':
        HTTPServer(('0.0.0.0', 8080), Identity).serve_forever()
    elif phase == 'topics':
        initialize()
    elif phase == 'normal':
        wait('Calendar HTTP', lambda: request('GET', '/api/v1/calendar/events') is not None)
        verify(create(895))
        late = create(820)
        rem = wait('late reminder expired', lambda: (r if (r := reminder(late['event'])) and r[2] == 'EXPIRED' else None))
        time.sleep(5)
        assert outbox(late['event']) is None and not durable(rem[1]), 'late reminder created work'
        print('verified late reminder expiry', flush=True)
    elif phase == 'outage':
        fact = create(895)
        rem = wait('outage reminder outboxed', lambda: (r if (r := reminder(fact['event'])) and r[2] == 'OUTBOXED' else None))
        def retry():
            row = outbox(fact['event'])
            if row and row[1] == 'DEAD_LETTER':
                raise AssertionError('outage exhausted retry budget')
            return row if (row and row[1] == 'PENDING' and 0 < row[2] < 100
                           and row[7] == 'KAFKA_PUBLISH_FAILURE'
                           and row[8] <= row[3] <= now() + dt.timedelta(seconds=10)) else None
        wait('bounded retry after broker failure', retry)
        unrelated = create(3600, False)
        assert request('GET', '/api/v1/calendar/events/' + unrelated['event'])['id'] == unrelated['event']
        fact['notificationId'] = str(rem[1])
        with open(STATE, 'w') as file:
            json.dump(fact, file)
        print('verified failed publish and independent Calendar HTTP', flush=True)
    elif phase == 'recovery':
        with open(STATE) as file:
            fact = json.load(file)
        assert str(reminder(fact['event'])[1]) == fact['notificationId']
        verify(fact)
    else:
        raise ValueError('unknown fixture phase')


if __name__ == '__main__':
    try:
        main()
    except Exception as error:
        detail = str(error) if isinstance(error, AssertionError) else ''
        trace = error.__traceback__
        while trace.tb_next:
            trace = trace.tb_next
        print(f'fixture failed in {sys.argv[1]} at line {trace.tb_lineno}: '
              f'{type(error).__name__} {detail}', file=sys.stderr)
        sys.exit(1)
