#!/usr/bin/env python3
"""Measures one process that has many waiting workflows: starts, idle costs, a crash, and the time until all go on.

    python3 tools/measure_capacity.py [--ref <git ref>] [--events 500] [--timers 500]

It builds the version (the present one as it is committed), so it needs git, Java, Maven, openssl and psql, and an EMPTY
database that it may fill: PGHOST, PGPORT, PGUSER, PGPASSWORD and PGDATABASE (default: agentic on localhost). The ports 18600
to 18602 have to be free. The default takes about a minute and a half. 10,000 workflows take about ten minutes.

Some workflows wait for an event, the others have a `wait`. The process is killed, and the next one begins when the `wait` of
all is over. So all timers are due at once. Settings are as delivered. It fails if a workflow does not complete or makes its
call more than once. The numbers belong to this machine, see docs/capacity.md.
"""
import argparse, concurrent.futures, http.server, json, os, pathlib, shutil, signal, sys, tempfile, threading, time, uuid

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
import try_rolling_release as rolling
from try_rolling_release import SERVICE, say, sql

CLIENTS = 10
DELIVERED = 500  # So many workflows get their event at the same time.
FLOW = """document: {{ dsl: '1.0.0', namespace: capacity, name: {name}, version: '1.0.0' }}
do:
  - waiting:
      {wait}
  - tell:
      call: http
      with: {{ method: post, endpoint: {{ uri: '${{ $workflow.input.service }}' }}, body: {{}} }}
"""


class Service(http.server.ThreadingHTTPServer):
    """The service that all workflows call, and the keys of the identity provider."""
    request_queue_size = 1000
    daemon_threads = True

    def __init__(self, identity):
        self.calls, lock = {}, threading.Lock()
        calls = self.calls

        class Handler(http.server.BaseHTTPRequestHandler):
            def log_message(self, *_):
                pass

            def answer(self, body):
                self.send_response(200)
                self.send_header('Content-Type', 'application/json')
                self.send_header('Content-Length', str(len(body)))
                self.end_headers()
                self.wfile.write(body)

            def do_GET(self):
                self.answer(identity.keys)

            def do_POST(self):
                self.rfile.read(int(self.headers.get('Content-Length') or 0))
                with lock:
                    calls[self.path] = calls.get(self.path, 0) + 1
                self.answer(b'{}')

        super().__init__(('127.0.0.1', 18600), Handler)
        threading.Thread(target=self.serve_forever, daemon=True).start()


class Identity(rolling.Identity):
    """Signs each token once and uses it for two minutes, so that the clients cost little."""

    def __init__(self, folder):
        super().__init__(folder)
        self.known, self.lock = {}, threading.Lock()

    def token(self, who, scope):
        with self.lock:
            token, since = self.known.get((who, scope), (None, 0))
            if time.time() - since > 120:
                token, since = super().token(who, scope), time.time()
                self.known[who, scope] = token, since
            return token


def settings():
    """Those of the delivered application, with its database and its callers."""
    for key, value in DELIVERED_SETTINGS():
        if key.startswith(('agentic.identity.', 'quarkus.datasource.')):
            yield key, value
    for key, value in {'tenant': 't1', 'kind': 'USER', 'subject': 'shop', 'source': 'urn:test:shop', 'types': 'capacity.go',
                       'definitions': 'capacity/event', 'correlations': 'waiting'}.items():
        yield f'agentic.events.producers.shop.{key}', value


DELIVERED_SETTINGS = rolling.settings


def patiently(replica, *arguments):
    """As a client should: it repeats a request that was refused because there is too much to do."""
    while True:
        status, answer = replica.call(*arguments)
        if status not in (429, 503):
            if status not in (200, 202):
                raise SystemExit(f'{arguments[:2]} was refused: {status} {answer}')
            return answer
        time.sleep(.1)


def together(work, items):
    """Does the work with all clients and returns the results and the seconds."""
    since = time.time()
    with concurrent.futures.ThreadPoolExecutor(CLIENTS) as clients:
        return list(clients.map(work, items)), time.time() - since


def start(replica, kind, number):
    return patiently(replica, 'POST', '/instances', {
        'definitionId': f'capacity/{kind}', 'definitionVersion': '1.0.0', 'idempotencyKey': str(uuid.uuid4()),
        'input': {'service': f'{SERVICE}/{kind}-{number}'}})['id']


def used(replica):
    """Seconds of CPU time, and megabytes in memory."""
    process = pathlib.Path('/proc', str(replica.process.pid))
    times = process.joinpath('stat').read_text().rsplit(')', 1)[1].split()
    pages = int(process.joinpath('statm').read_text().split()[1])
    return (int(times[11]) + int(times[12])) / os.sysconf('SC_CLK_TCK'), pages * os.sysconf('SC_PAGE_SIZE') / 1e6


def number(query):
    return int(sql(query))


def wait_for(what, condition, limit):
    since = time.time()
    while not condition():
        if time.time() - since > limit:
            raise SystemExit(f'timed out: {what}')
        time.sleep(.5)


def main():
    options = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    options.add_argument('--ref', default='HEAD', help='the version to measure, by default the present one as it is committed')
    options.add_argument('--events', type=int, default=500, help='how many workflows wait for an event')
    options.add_argument('--timers', type=int, default=500, help='how many workflows have a wait')
    options = options.parse_args()
    for name, value in {'PGHOST': 'localhost', 'PGPORT': '5432', 'PGUSER': 'postgres', 'PGPASSWORD': 'postgres', 'PGDATABASE': 'agentic'}.items():
        os.environ.setdefault(name, value)
    if sql("select count(*) from pg_class c join pg_namespace n on n.oid = c.relnamespace where n.nspname in ('public', 'task', 'audit')") != '0':
        raise SystemExit('The database is not empty. This measurement needs one of its own.')
    total = options.events + options.timers
    patience = 120 + total / 10
    pause = 15 + options.timers // 20  # Long enough to start all of them before the first is due.
    folder = pathlib.Path(tempfile.mkdtemp(prefix='capacity-'))
    rolling.settings = settings
    rolling.FLOWS = []
    for name, wait in (('event', 'listen: { to: { one: { with: { type: capacity.go } } } }'), ('timer', f'wait: {{ seconds: {pause} }}')):
        rolling.FLOWS.append(folder / f'capacity-{name}.yaml')
        rolling.FLOWS[-1].write_text(FLOW.format(name=name, wait=wait))
    replicas = []
    try:
        jar = rolling.build(options.ref, folder / 'build')
        identity = Identity(folder)
        service = Service(identity)

        def replica(name):
            replicas.append(rolling.Replica(jar, name, 18601 + len(replicas), identity, folder))
            return replicas[-1]

        first = replica('first')
        events, seconds = together(lambda each: start(first, 'event', each), range(options.events))
        if events:
            say(f'{len(events)} workflows that wait for an event: {len(events) / seconds:.0f} starts in a second')
            wait_for('all wait', lambda: number("select count(*) from task.instance where status = 'WAITING'") >= len(events), patience)
            before = used(first)[0]
            time.sleep(10)
            cpu, memory = used(first)
            connections = number("select count(*) from pg_stat_activity where application_name like 'open-workflow %'")
            say(f'idle: {(cpu - before) * 10:.0f}% of one CPU, {memory:.0f} MB of memory, {connections} connections')
        timers, seconds = together(lambda each: start(first, 'timer', each), range(options.timers))
        due = time.time() + pause + 5
        if timers:
            say(f'{len(timers)} workflows with a wait: {len(timers) / seconds:.0f} starts in a second')
            if service.calls:
                raise SystemExit('The first timers were due before all workflows had begun. This machine is too slow for so many.')
        time.sleep(3)  # The records of a wait follow its start.
        first.stop(signal.SIGKILL)
        if timers:
            time.sleep(max(0, due - time.time()))

        since = time.time()
        second = replica('second')
        say(f'the next process is ready after {time.time() - since:.0f} s')
        going = ("select count(*) from task.instance where status in ('COMPLETED', 'FAILED', 'CANCELLED') or holder = "
                 "(select id from task.runtime_process order by started_at desc limit 1)")
        wait_for('all go on', lambda: number(going) == total, patience)
        say(f'all {total} workflows go on after {time.time() - since:.0f} s')
        if timers:
            wait_for('all timers', lambda: number("select count(*) from task.instance where definition_id = 'capacity/timer' "
                                                  "and status <> 'RUNNING' and status <> 'WAITING'") == len(timers), patience)
            say(f'all {len(timers)} workflows whose wait was over have ended after {time.time() - since:.0f} s')
        sample = events[:DELIVERED]
        if sample:
            _, seconds = together(lambda instance: patiently(second, 'POST', f'/instances/{instance}/events/waiting', {
                'specversion': '1.0', 'source': 'urn:test:shop', 'id': str(uuid.uuid4()), 'type': 'capacity.go', 'data': {}},
                'shop', 'oa.events.receive', 'application/cloudevents+json'), sample)
            ended = "select count(*) from task.instance where definition_id = 'capacity/event' and status <> 'WAITING' and status <> 'RUNNING'"
            sent = time.time() - seconds
            wait_for('all events', lambda: number(ended) == len(sample), patience)
            say(f'{len(sample)} events: received in {seconds:.0f} s, all used after {time.time() - sent:.0f} s')
        bad = number("select count(*) from task.instance where status in ('FAILED', 'CANCELLED')")
        calls = list(service.calls.values())
        expected = len(timers) + len(sample)
        if bad or len(calls) != expected or max(calls, default=1) > 1:
            say(f'FAULT: {bad} workflows failed, {len(calls)} of {expected} made their call, {sum(count > 1 for count in calls)} '
                f'of them more than once. The logs are in {folder}')
            return 1
        say(f'PASS: {expected} workflows completed, and each made its call once')
        shutil.rmtree(folder)
        return 0
    finally:
        for each in replicas:
            if each.process.poll() is None:
                each.process.kill()


if __name__ == '__main__':
    sys.exit(main())
