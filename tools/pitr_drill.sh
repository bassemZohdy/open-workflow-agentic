#!/usr/bin/env bash
# Drill for point-in-time recovery (docs/backup-and-restore.md): a PostgreSQL server of its own with a base backup and an archive
# of its write-ahead log is lost while it is written to, and restored from the two. Prints what is lost and how long it takes.
# Usage: tools/pitr_drill.sh [megabytes of data] [archive_timeout in seconds]   Not as root. PG_BIN names the server's programs.
set -euo pipefail
size=${1:-100} timeout=${2:-5}
bin=${PG_BIN:-$(ls -d /usr/lib/postgresql/*/bin | sort -V | tail -1)}
dir=$(mktemp -d); mkdir "$dir/archive" "$dir/socket"; writer=
stop() {
  [ -z "$writer" ] || kill "$writer" 2>/dev/null || true
  for data in "$dir/lost" "$dir/restored"; do "$bin/pg_ctl" -D "$data" -m immediate stop >/dev/null 2>&1 || true; done
  rm -rf "$dir"
}
trap stop EXIT
ask() { "$bin/psql" -X -h "$dir/socket" -U drill -d postgres -v ON_ERROR_STOP=1 -Atqc "$1"; }
start() { "$bin/pg_ctl" -D "$1" -l "$1.log" -w -t 600 start >/dev/null || { cat "$1.log"; exit 1; }; }
history="select system_identifier || ', timeline ' || left(pg_walfile_name(pg_current_wal_lsn()), 8) from pg_control_system()"

"$bin/initdb" -D "$dir/lost" -U drill -A trust -E UTF8 --locale=C >/dev/null
cat >> "$dir/lost/postgresql.conf" <<CONF
listen_addresses = ''
unix_socket_directories = '$dir/socket'
archive_mode = on
archive_timeout = ${timeout}s
archive_command = 'test ! -f $dir/archive/%f && cp %p $dir/archive/%f.part && mv $dir/archive/%f.part $dir/archive/%f'
CONF
start "$dir/lost"
ask "create table filler as select n, repeat(md5(n::text), 30) as text from generate_series(1, $size * 1000) n"
ask "create table work (number bigint generated always as identity, at timestamptz not null default clock_timestamp())"
echo "server:            $(ask "$history")"
begin=$(date +%s%N)
"$bin/pg_basebackup" -h "$dir/socket" -U drill -D "$dir/restored" -c fast
echo "base backup:       $(( ($(date +%s%N) - begin) / 1000000 )) ms for $(du -sm "$dir/restored" | cut -f1) MB"

( while echo "insert into work default values; select pg_sleep(0.02);"; do :; done | "$bin/psql" -X -h "$dir/socket" -U drill -d postgres -Atq >/dev/null 2>&1 ) &
writer=$!
sleep $(( timeout * 3 + 2 ))
last=$(ask "select max(number) || ' ' || extract(epoch from max(at)) from work")
"$bin/pg_ctl" -D "$dir/lost" -m immediate stop >/dev/null # The rest of its log is lost with it.
kill "$writer" 2>/dev/null || true; writer=

begin=$(date +%s%N)
echo "restore_command = 'cp $dir/archive/%f %p'" >> "$dir/restored/postgresql.conf"
touch "$dir/restored/recovery.signal"
start "$dir/restored"
until [ "$(ask 'select pg_is_in_recovery()')" = f ]; do sleep 0.1; done
echo "restored:          $(( ($(date +%s%N) - begin) / 1000000 )) ms"
echo "restored server:   $(ask "$history")"
read -r number at <<< "$last"
echo "lost at least:     $(ask "select $number - max(number) || ' of $number transactions, the last ' || round($at - extract(epoch from max(at)), 1) || ' s' from work")"
ask "select 'the restored server has only ' || count(*) || ' rows' from filler having count(*) <> $size * 1000"
[ "$(ask 'select count(*) > 0 from work')" = t ] || { echo "nothing after the base backup was restored"; exit 1; }
