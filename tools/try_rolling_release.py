#!/usr/bin/env python3
"""Replaces two replicas of an earlier version by the present one, one after the other, while 21 workflows run.

    python3 tools/try_rolling_release.py <earlier git ref> [--kill]

It builds both versions (the present one as it is committed), so it needs git, Java, Maven, openssl and psql, and an EMPTY
database that it may fill: PGHOST, PGPORT, PGUSER, PGPASSWORD and PGDATABASE (default: agentic on localhost). With --kill the
second replica is killed instead of stopped. The ports 18600 to 18604 have to be free. It takes about five minutes.

It fails if a workflow does not complete, if a call that had its answer is made again, or if a repeated call that is approved
(agentic.effects.calls) has another key. See docs/lifecycle.md, 9.22.
"""
import argparse, base64, http.server, json, os, pathlib, shutil, signal, subprocess, sys, tempfile, threading
import time, urllib.error, urllib.request, uuid

ROOT = pathlib.Path(__file__).resolve().parent.parent
TESTS = ROOT / 'apps/app-runtime/src/test/resources/flow'
FLOWS = [TESTS / f'{name}.yaml' for name in ('effect-order', 'event-order', 'human-approval', 'overload')] \
    + sorted((ROOT / 'tools/rolling-release').glob('*.yaml'))
KINDS = {'calls': 'load-test/three-calls', 'ledger': 'effect-test/order', 'human': 'human-test/approval',
         'event': 'event-test/order', 'pause': 'upgrade/pause', 'retry': 'upgrade/retry', 'loop': 'upgrade/loop'}
SERVICE = 'http://localhost:18600'
HELD = ('one', 'charge', 'visit-b')  # The service does not answer these until both versions have changed places.
START = time.time()


def say(text):
    print(f'{time.time() - START:6.1f} {text}', flush=True)


def build(ref, folder):
    archive = subprocess.run(['git', '-C', ROOT, 'archive', ref], check=True, capture_output=True).stdout
    folder.mkdir()
    subprocess.run(['tar', '-xf', '-', '-C', folder], input=archive, check=True)
    flows = folder / 'apps/app-runtime/src/main/resources/flow'
    flows.mkdir(parents=True, exist_ok=True)
    for flow in FLOWS:
        shutil.copy(flow, flows)
    subprocess.run(['mvn', '-q', '-B', '-pl', 'apps/app-runtime', '-am', '-DskipTests', '-DskipITs', 'package'], cwd=folder, check=True)
    say(f'{ref} is built')
    return folder / 'apps/app-runtime/target/quarkus-app/quarkus-run.jar'


def sql(query):
    return subprocess.run(['psql', '-XAt', '-v', 'ON_ERROR_STOP=1', '-c', query], check=True, capture_output=True,
                          text=True).stdout.strip()


def b64(data):
    return base64.urlsafe_b64encode(data).rstrip(b'=').decode()


class Identity:
    """Issues tokens like an identity provider. Its key exists only during this run."""

    def __init__(self, folder):
        self.key = folder / 'key.pem'
        subprocess.run(['openssl', 'genrsa', '-out', self.key, '2048'], check=True, capture_output=True)
        text = subprocess.run(['openssl', 'rsa', '-in', self.key, '-noout', '-modulus'], check=True, capture_output=True, text=True)
        modulus = bytes.fromhex(text.stdout.strip().split('=')[1])
        self.keys = json.dumps({'keys': [{'kty': 'RSA', 'use': 'sig', 'alg': 'RS256', 'kid': 'k1', 'n': b64(modulus),
                                          'e': 'AQAB'}]}).encode()

    def token(self, who, scope):
        now = int(time.time())
        content = '.'.join(b64(json.dumps(part).encode()) for part in (
            {'alg': 'RS256', 'kid': 'k1', 'typ': 'JWT'},
            {'iss': SERVICE, 'sub': who, 'aud': 'oa-api', 'iat': now, 'exp': now + 300, 'jti': str(uuid.uuid4()),
             'tenant': 't1', 'scope': scope}))
        signed = subprocess.run(['openssl', 'dgst', '-sha256', '-sign', self.key], input=content.encode(), check=True,
                                capture_output=True).stdout
        return f'{content}.{b64(signed)}'


class Service(http.server.ThreadingHTTPServer):
    """The service that all workflows call, and the keys of the identity provider."""
    request_queue_size = 100
    daemon_threads = True

    def __init__(self, identity):
        self.calls, self.lock, self.open = [], threading.Lock(), threading.Event()
        service = self

        class Handler(http.server.BaseHTTPRequestHandler):
            def log_message(self, *_):
                pass

            def answer(self, status, body):
                self.send_response(status)
                self.send_header('Content-Type', 'application/json')
                self.send_header('Content-Length', str(len(body)))
                self.end_headers()
                self.wfile.write(body)

            def do_GET(self):
                self.answer(200, identity.keys)

            def do_POST(self):
                body = self.rfile.read(int(self.headers.get('Content-Length') or 0))
                _, workflow, what = self.path.split('/', 2)
                if what == 'effect':
                    what = str(json.loads(body)['mode'])
                with service.lock:
                    service.calls.append((workflow, what, self.headers.get('Idempotency-Key')))
                    first = service.count(workflow, what) == 1
                if what in HELD:
                    service.open.wait(300)
                try:
                    self.answer(503 if what == 'fails-once' and first else 200, b'{}')
                except OSError:
                    pass  # The replica that asked is gone.

        super().__init__(('127.0.0.1', 18600), Handler)
        threading.Thread(target=self.serve_forever, daemon=True).start()

    def count(self, workflow, what):
        return sum(call[:2] == (workflow, what) for call in self.calls)


def settings():
    yield from {'agentic.identity.issuer': SERVICE, 'agentic.identity.jwks-uri': SERVICE + '/jwks',
                'agentic.identity.audience': 'oa-api', 'agentic.reconciler.multi-replica': 'true',
                'agentic.reconciler.interval': 'PT2S', 'agentic.reconciler.start-stale-after': 'PT5S',
                'agentic.reconciler.start-backoff': 'PT1S', 'agentic.effects.refuse-unapproved': 'false',
                'quarkus.datasource.username': os.environ['PGUSER'],
                'quarkus.datasource.password': os.environ['PGPASSWORD'], 'quarkus.datasource.jdbc.url':
                    'jdbc:postgresql://{PGHOST}:{PGPORT}/{PGDATABASE}'.format(**os.environ)}.items()
    for name, position in (('charge', 'do/0/order/try/0/charge'), ('ship', 'do/0/order/try/1/ship'), ('gift', 'do/1/gifts/do/0/gift')):
        for key, value in {'definition': 'effect-test/order', 'definition-version': '1.0.0', 'position': position,
                           'replay-window': 'PT1H', 'rejected-statuses': '422'}.items():
            yield f'agentic.effects.calls.{name}.{key}', value
    for key, value in {'tenant': 't1', 'definition': 'human-test/approval', 'definition-version': '1.0.0',
                       'position': 'do/0/approval', 'title': 'Approve', 'instructions': 'Read it.', 'risk-tier': 'HIGH',
                       'policy-id': 'risk-policy', 'policy-version': '7', 'assignee': 'alice'}.items():
        yield f'agentic.human.steps.approval.{key}', value
    for key, value in {'tenant': 't1', 'kind': 'USER', 'subject': 'shop', 'source': 'urn:test:shop',
                       'types': 'order.paid,order.delivered', 'definitions': 'event-test/order',
                       'correlations': 'payment,delivery'}.items():
        yield f'agentic.events.producers.shop.{key}', value


class Replica:
    def __init__(self, jar, name, port, identity, folder):
        self.name, self.port, self.identity, self.log = name, port, identity, folder / f'{name}.log'
        with open(self.log, 'w') as log:
            self.process = subprocess.Popen(['java', '-Xmx1g', *(f'-D{key}={value}' for key, value in settings()),
                                             f'-Dquarkus.http.port={port}', '-jar', str(jar)], stdout=log, stderr=subprocess.STDOUT)
        until(f'{name} is ready', self.ready, 90)
        say(f'{name} is ready')

    def ready(self):
        if self.process.poll() is not None:
            raise SystemExit(f'{self.name} did not start:\n' + self.log.read_text()[-4000:])
        try:
            return self.call('GET', '/q/health/ready')[0] == 200
        except OSError:
            return False

    def call(self, method, path, body=None, who='bob', scope='oa.operate oa.inspect', content='application/json'):
        request = urllib.request.Request(f'http://localhost:{self.port}{path}', method=method,
                                         data=None if body is None else json.dumps(body).encode(),
                                         headers={'Content-Type': content, 'Authorization': 'Bearer ' + self.identity.token(who, scope)})
        try:
            with urllib.request.build_opener(urllib.request.ProxyHandler({})).open(request, timeout=30) as answer:
                return answer.status, json.loads(answer.read() or b'null')
        except urllib.error.HTTPError as refused:
            return refused.code, refused.read().decode()[:300]

    def expect(self, *arguments):
        status, answer = self.call(*arguments)
        if status not in (200, 202):
            raise SystemExit(f'{self.name}: {arguments[:2]} was refused: {status} {answer}')
        return answer

    def stop(self, how):
        self.process.send_signal(how)
        self.process.wait(60)
        say(f'{self.name} has ended ({how.name})')


def until(what, condition, limit=60):
    end = time.time() + limit
    while not condition():
        if time.time() > end:
            raise SystemExit(f'timed out: {what}')
        time.sleep(.2)


def begin(replica, service, group):
    """Starts one workflow of each kind, and waits until each is at its place."""
    ids = {}
    for kind, definition in KINDS.items():
        url = f'{SERVICE}/{kind}-{group}/'
        ids[f'{kind}-{group}'] = replica.expect('POST', '/instances', {
            'definitionId': definition, 'definitionVersion': '1.0.0', 'idempotencyKey': str(uuid.uuid4()),
            'input': {'service': url, 'effectUrl': url + 'effect', 'order': '7', 'changing': False}})['id']
    places = {'calls': 'one', 'ledger': 'charge', 'loop': 'visit-b', 'retry': 'tell', 'pause': 'first'}
    waiting = f"select count(*) from task.instance where status = 'WAITING' and id in ('{ids[f'human-{group}']}', '{ids[f'event-{group}']}')"
    until(f'the workflows of group {group} are at their places', lambda: sql(waiting) == '2' and all(
        service.count(f'{kind}-{group}', what) for kind, what in places.items()))
    time.sleep(1.5)  # The records of a wait or a delay follow the call before it.
    return ids


def answer(replica, ids, group):
    """Everything that the workflows of a group wait for, except for the service."""
    for step, type_, data in (('payment', 'order.paid', {'order': '7', 'amount': 50}), ('delivery', 'order.delivered', {'carrier': 'bike'})):
        replica.expect('POST', f"/instances/{ids[f'event-{group}']}/events/{step}", {
            'specversion': '1.0', 'source': 'urn:test:shop', 'id': str(uuid.uuid4()), 'type': type_, 'data': data},
            'shop', 'oa.events.receive', 'application/cloudevents+json')
    tasks = replica.expect('GET', '/human-tasks?mine=true&status=IN_PROGRESS&limit=200', None, 'alice', 'human-task:decide')
    task = next(task['id'] for task in tasks['items'] if task['instanceId'] == ids[f'human-{group}'])
    replica.expect('POST', f'/human-tasks/{task}/decision', {
        'decisionId': '01MAV5' + uuid.uuid4().hex.upper()[:20], 'expectedVersion': 0, 'outcome': 'APPROVE'}, 'alice', 'human-task:decide')


def faults(service, ids):
    ended = dict(line.split('|') for line in sql('select id, status from task.instance').splitlines())
    for name, id_ in ids.items():
        if ended.get(id_) != 'COMPLETED':
            yield f'{name} is {ended.get(id_)}'
    expected = {'calls': ('one', 'two', 'three'), 'ledger': ('charge', 'ship', 'gift'), 'human': ('APPROVE',),
                'event': ('paid 50', 'delivered by bike'), 'pause': ('first', 'last'), 'retry': ('fails-once', 'tell', 'last'),
                'loop': ('visit-a', 'visit-b', 'visit-c', 'left', 'right')}
    twice = ('gift', 'fails-once')  # A loop of two rounds, and the attempt after the failure.
    for name in ids:
        for what in expected[name.split('-')[0]]:
            keys = [key for workflow, call, key in service.calls if (workflow, call) == (name, what)]
            wanted = 2 if what in twice else 1
            if len(keys) < wanted or len(keys) > wanted and what not in HELD:
                yield f'{name} made the call {what} {len(keys)} times instead of {wanted}'
            if name.startswith('ledger') and (None in keys or len(set(keys)) != wanted):
                yield f'{name} made the call {what} with these keys: {keys}'


def main():
    options = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    options.add_argument('earlier', help='the version that is replaced, for example a tag or a commit')
    options.add_argument('--kill', action='store_true', help='kill the second replica instead of stopping it')
    options = options.parse_args()
    for name, value in {'PGHOST': 'localhost', 'PGPORT': '5432', 'PGUSER': 'postgres', 'PGPASSWORD': 'postgres', 'PGDATABASE': 'agentic'}.items():
        os.environ.setdefault(name, value)
    if sql("select count(*) from pg_class c join pg_namespace n on n.oid = c.relnamespace where n.nspname in ('public', 'task', 'audit')") != '0':
        raise SystemExit('The database is not empty. This check needs one of its own.')
    folder = pathlib.Path(tempfile.mkdtemp(prefix='rolling-release-'))
    replicas = []
    try:
        old, new = build(options.earlier, folder / 'old'), build('HEAD', folder / 'new')
        identity = Identity(folder)
        service = Service(identity)

        def replica(jar, name):
            replicas.append(Replica(jar, name, 18601 + len(replicas), identity, folder))
            return replicas[-1]

        old1, old2 = replica(old, 'old1'), replica(old, 'old2')
        ids = begin(old1, service, 'a')
        new1 = replica(new, 'new1')
        ids |= begin(new1, service, 'b')
        old1.stop(signal.SIGTERM)
        ids |= begin(old2, service, 'c')  # The earlier version still works after the migrations of the present one.
        new2 = replica(new, 'new2')
        old2.stop(signal.SIGKILL if options.kill else signal.SIGTERM)
        service.open.set()
        for target, group in ((new1, 'a'), (new2, 'b'), (new1, 'c')):
            answer(target, ids, group)
        deadline = time.time() + 150
        while time.time() < deadline and sql("select count(*) from task.instance where status = 'COMPLETED'") != str(len(ids)):
            time.sleep(.5)
        found = list(faults(service, ids))
        for fault in found:
            say('FAULT: ' + fault)
        if found:
            say(f'The logs are in {folder}')
            return 1
        repeated = sum(max(0, service.count(name, what) - 1) for name in ids for what in HELD)
        say(f'PASS: all {len(ids)} workflows completed. {repeated} calls without an answer were made again, no others.')
        shutil.rmtree(folder)
        return 0
    finally:
        for each in replicas:
            if each.process.poll() is None:
                each.process.kill()


if __name__ == '__main__':
    sys.exit(main())
