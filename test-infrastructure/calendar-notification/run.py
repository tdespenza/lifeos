#!/usr/bin/env python3
"""Run the broker proof in a disposable Compose project; never use the development stack."""
import os
import pathlib
import signal
import shutil
import subprocess
import sys
import tempfile
import uuid

ROOT = pathlib.Path(__file__).resolve().parents[2]
COMPOSE = pathlib.Path(__file__).with_name('compose.yml')
PROJECT = 'calendar-proof-' + uuid.uuid4().hex[:12]


def run(command, timeout, env=None):
    print('+ ' + ' '.join(command), flush=True)
    subprocess.run(command, cwd=ROOT, env=env, check=True, timeout=timeout)


def main():
    scratch = tempfile.mkdtemp(prefix='lifeos-calendar-proof-')
    compose = ['docker', 'compose', '--project-name', PROJECT, '--profile', 'driver', '-f', str(COMPOSE)]
    failed = False
    def terminate(signum, frame):
        raise SystemExit(128 + signum)

    signal.signal(signal.SIGTERM, terminate)
    try:
        env = os.environ.copy()
        env['HOME'] = scratch
        env['GRADLE_USER_HOME'] = os.path.join(scratch, 'gradle')
        run(['docker', 'info', '--format', '{{.ServerVersion}}'], 30)
        run(['./gradlew', '--no-daemon', ':services:calendar-service:bootJar',
             ':services:notification-service:bootJar'], 600, env)
        run(compose + ['build', 'identity', 'calendar', 'notification', 'driver'], 600)
        run(compose + ['up', '-d', '--wait', '--wait-timeout', '180', 'kafka', 'calendar-db', 'notification-db', 'identity'], 210)
        run(compose + ['run', '--rm', 'driver', 'topics'], 90)
        run(compose + ['up', '-d', 'calendar', 'notification'], 90)
        run(compose + ['run', '--rm', 'driver', 'normal'], 300)
        run(compose + ['stop', '-t', '10', 'kafka'], 30)
        run(compose + ['run', '--rm', 'driver', 'outage'], 180)
        run(compose + ['up', '-d', '--wait', '--wait-timeout', '180', 'kafka'], 210)
        run(compose + ['run', '--rm', 'driver', 'recovery'], 300)
    except (subprocess.SubprocessError, OSError) as error:
        failed = True
        print('broker proof failed: ' + type(error).__name__, file=sys.stderr, flush=True)
    finally:
        try:
            run(compose + ['down', '--volumes', '--remove-orphans', '--rmi', 'local', '--timeout', '10'], 90)
        except (subprocess.SubprocessError, OSError) as error:
            failed = True
            print('fixture teardown failed: ' + type(error).__name__, file=sys.stderr, flush=True)
        try:
            shutil.rmtree(scratch)
        except OSError:
            failed = True
            print('scratch cleanup failed', file=sys.stderr, flush=True)
    if failed:
        sys.exit(1)
    print('Local Calendar-to-Notification broker proof passed; no provider delivery was exercised.')


if __name__ == '__main__':
    main()
