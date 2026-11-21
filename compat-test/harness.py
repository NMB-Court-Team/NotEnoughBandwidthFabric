#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Per-mod compatibility harness for NotEnoughBandwidth (Minecraft 26.2 / Fabric).

Usage (run from the project root, or anywhere: paths are derived from this file):
    python compat-test/harness.py --dry-run
    python compat-test/harness.py --baseline
    python compat-test/harness.py --only axiom,dbtools
    python compat-test/harness.py                 # full matrix

For every mod it enables the mod plus its declared dependencies (transitively,
per side) and disables every other mod in run-client/mods and run-server/mods.
It then starts the dev dedicated server and the dev client with quickPlay, waits
for the server to confirm `DevPlayer joined the game`, keeps observing for
--post seconds and classifies the outcome from both logs.
"""

import argparse
import glob
import json
import os
import re
import shutil
import socket
import subprocess
import sys
import time

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(HERE)
META = os.path.join(HERE, 'meta.json')
TPL_DIR = os.path.join(HERE, 'templates')
CLIENT_DIR = os.path.join(ROOT, 'run-client')
SERVER_DIR = os.path.join(ROOT, 'run-server')
REPORT_ROOT = os.path.join(ROOT, 'compat-reports')

JAVA_CANDIDATES = [
    r'F:\Java\zulu25.38.201-ca-jdk25.0.5.1-win_x64\bin\java.exe',
    r'C:\Users\28146\.jdks\azul-25.0.3\bin\java.exe',
]
JAVA = next((p for p in JAVA_CANDIDATES if os.path.isfile(p)), JAVA_CANDIDATES[0])

PLATFORM_DEPS = {'fabricloader', 'minecraft', 'java'}
BASELINE = ['fabric-api', 'fabric-language-kotlin']
PLAYER = 'DevPlayer'

SERVER_DONE = 'Done ('
JOIN_LINE = PLAYER + ' joined the game'
NEB_RE = re.compile(r'^\s*-\s+notenoughbandwidth\b', re.M)

# Only markers that belong to the game connection itself. Generic network errors
# ("Read timed out", "Connection reset", ...) are emitted by mods for their own
# HTTP requests (Xaero, update checkers) and must not count as a disconnect.
CLIENT_DISCONNECT_RE = re.compile(
    r'Client disconnected with reason|Internal Exception|Network Protocol Error|'
    r'网络协议|Lost connection to the server|Disconnected from server', re.I)
SERVER_DISCONNECT_RE = re.compile(r'%s lost connection' % PLAYER, re.I)


# ---------------------------------------------------------------- mod metadata

def load_meta():
    with open(META, encoding='utf-8') as fh:
        return json.load(fh)


def closure_ids(meta, side, seeds):
    """Transitive dependency ids of `seeds` on one side (no platform/baseline)."""
    entries = {e['id']: e for e in meta[side]}
    side_ids = set(entries)
    selected = {s for s in seeds if s in side_ids}
    changed = True
    while changed:
        changed = False
        for mid in list(selected):
            for dep in entries[mid]['depends']:
                if dep in selected or dep in PLATFORM_DEPS or dep.startswith('fabric-'):
                    continue
                if dep in side_ids:
                    selected.add(dep)
                    changed = True
                    continue
                hosts = [p['jar'] for p in meta['provided'].get(dep, []) if p['side'] == side]
                if not hosts:
                    continue
                selected_jars = {entries[i]['jar'] for i in selected}
                if any(h in selected_jars for h in hosts):
                    continue
                host_id = next((e['id'] for e in meta[side] if e['jar'] == hosts[0]), None)
                if host_id and host_id not in selected:
                    selected.add(host_id)
                    changed = True
    return selected


ALL_MODS = '__all__'
EXCLUDED = set()


def enabled_sets(meta, target):
    ids = {s: {e['id'] for e in meta[s]} for s in ('client', 'server')}
    if target == ALL_MODS:
        return {side: (ids[side] | set(BASELINE)) - EXCLUDED
                for side in ('client', 'server')}
    result = {}
    for side in ('client', 'server'):
        other = 'server' if side == 'client' else 'client'
        seeds = set()
        if target and target in ids[side]:
            seeds.add(target)
        if target and target in ids[other]:
            seeds |= closure_ids(meta, other, {target}) & ids[side]
        result[side] = closure_ids(meta, side, seeds) | set(BASELINE)
    return result


# ------------------------------------------------------------------ mod files

def jar_stem(fn):
    if fn.endswith('.jar.disabled'):
        return fn[:-13]
    if fn.endswith('.jar'):
        return fn[:-4]
    return None


class ModDir:
    def __init__(self, path):
        self.path = path
        self.original = {}
        for fn in os.listdir(path):
            stem = jar_stem(fn)
            if stem is not None:
                self.original[stem] = 'jar' if fn.endswith('.jar') else 'disabled'

    def _name(self, stem, state):
        return stem + ('.jar' if state == 'jar' else '.jar.disabled')

    def current(self, stem):
        for state in ('jar', 'disabled'):
            if os.path.exists(os.path.join(self.path, self._name(stem, state))):
                return state
        return None

    def apply(self, enabled_stems):
        for stem in self.original:
            want = 'jar' if stem in enabled_stems else 'disabled'
            cur = self.current(stem)
            if cur != want and cur is not None:
                os.rename(os.path.join(self.path, self._name(stem, cur)),
                          os.path.join(self.path, self._name(stem, want)))

    def restore(self):
        self.apply({s for s, st in self.original.items() if st == 'jar'})


def stems_for(meta, side, ids):
    return {e['jar'].rsplit('.jar', 1)[0] if e['jar'].endswith('.jar') else e['jar']
            for e in meta[side] if e['id'] in ids}


# ------------------------------------------------------------------- processes

def kill_pid(pid):
    try:
        subprocess.run(['taskkill', '/F', '/T', '/PID', str(pid)],
                       capture_output=True, timeout=30)
    except Exception:
        pass


def kill_proc(proc):
    if proc is None:
        return
    kill_pid(proc.pid)
    try:
        proc.wait(timeout=20)
    except Exception:
        pass


def stop_server(proc, timeout=25):
    """Ask the dedicated server to stop cleanly so the world is saved."""
    if proc is None or proc.poll() is not None:
        return
    try:
        if proc.stdin:
            proc.stdin.write(b'stop\n')
            proc.stdin.flush()
    except Exception:
        pass
    try:
        proc.wait(timeout=timeout)
        return
    except Exception:
        pass
    kill_proc(proc)


def kill_stale():
    """Kill java processes that belong to earlier harness runs."""
    ps = (r"$p=Get-CimInstance Win32_Process -Filter \"Name='java.exe'\" | "
          r"Where-Object { $_.CommandLine -like '*conflict-logs*launch-*.args*' -or "
          r"$_.CommandLine -like '*compat-reports*launch-*.args*' }; "
          r"if($p){ $p | ForEach-Object { Stop-Process -Id $_.ProcessId -Force; "
          r"Write-Output ('killed ' + $_.ProcessId) } } else { Write-Output 'none' }")
    try:
        out = subprocess.run(['powershell', '-NoProfile', '-Command', ps],
                             capture_output=True, text=True, encoding='utf-8',
                             errors='replace', timeout=60)
        txt = (out.stdout or '').strip()
        if txt and txt != 'none':
            print('[cleanup]', txt, flush=True)
    except Exception as exc:
        print('[cleanup] failed:', exc, flush=True)


def port_open(port=25565):
    s = socket.socket()
    s.settimeout(0.5)
    try:
        return s.connect_ex(('127.0.0.1', port)) == 0
    finally:
        s.close()


def wait_port_free(timeout=45):
    end = time.time() + timeout
    while time.time() < end:
        if not port_open():
            return True
        time.sleep(1)
    return not port_open()


# ----------------------------------------------------------------- log helper

def read_text(path):
    try:
        with open(path, 'r', encoding='utf-8', errors='replace') as fh:
            return fh.read()
    except FileNotFoundError:
        return ''
    except OSError:
        return ''


def wait_for(path, needle, timeout, proc=None, other_proc=None):
    end = time.time() + timeout
    while time.time() < end:
        text = read_text(path)
        if needle in text:
            return True, text
        if proc is not None and proc.poll() is not None:
            return False, read_text(path)
        if other_proc is not None and other_proc.poll() is not None:
            return False, read_text(path)
        time.sleep(0.4)
    return False, read_text(path)


EXCERPT_RE = re.compile(
    r'disconnect|Disconnected|Internal Exception|Network Protocol|网络协议|'
    r'lost connection|Lost connection|joined the game|left the game|'
    r'Exception in|Exception:|ERROR|WARN.*(packet|Packet|payload|Payload|decode|Decode|'
    r'encode|Encode|netty|Netty)|notenoughbandwidth|Stopping!|crash|Crash',
    re.I)


def excerpt(text, limit=80):
    lines = text.splitlines()
    hits = []
    for i, ln in enumerate(lines):
        if EXCERPT_RE.search(ln):
            for j in range(i, min(len(lines), i + 3)):
                if j not in [h[0] for h in hits]:
                    hits.append((j, lines[j]))
        if len(hits) >= limit:
            break
    return '\n'.join('L%d: %s' % (i + 1, lines[i]) for i, _ in sorted(hits))


# ---------------------------------------------------------------- test runner

class Test:
    def __init__(self, seq, target, meta, run_root):
        self.seq = seq
        self.target = target
        self.sets = enabled_sets(meta, target) if target else {
            'client': set(BASELINE), 'server': set(BASELINE)}
        name = 'all-mods' if target == ALL_MODS else (target or 'baseline')
        self.dir = os.path.join(run_root, '%02d-%s' % (seq, name))
        os.makedirs(self.dir, exist_ok=True)
        self.attempts = []
        self.verdict = None
        self.enabled_jars = {}
        self.neb = {}

    def write_result(self):
        label = 'all-mods' if self.target == ALL_MODS else (self.target or 'baseline')
        lines = []
        lines.append('test: %s' % label)
        lines.append('directory: %s' % self.dir)
        lines.append('final verdict: %s' % self.verdict)
        lines.append('')
        for side in ('client', 'server'):
            lines.append('%s enabled (%d): %s' % (
                side, len(self.enabled_jars[side]), '; '.join(self.enabled_jars[side])))
            lines.append('%s NEB loaded: %s' % (side, self.neb.get(side)))
        lines.append('')
        for i, a in enumerate(self.attempts, 1):
            lines.append('attempt %d: %s' % (i, a['verdict']))
            lines.append('  joined: %s  joined_at: %s  duration: %.1fs' % (
                a.get('joined'), a.get('joined_at'), a.get('duration', 0)))
            for k in ('disconnect', 'crash', 'notes'):
                if a.get(k):
                    lines.append('  %s: %s' % (k, str(a[k]).replace('\n', ' | ')[:600]))
            if a.get('log_tail'):
                lines.append('  client tail: %s' % a['log_tail'].replace('\n', ' | ')[:600])
        with open(os.path.join(self.dir, 'result.txt'), 'w', encoding='utf-8') as fh:
            fh.write('\n'.join(lines) + '\n')


def _is_project_classpath_entry(entry):
    """True for the project's own build output, where NEB's classes live.

    The argfile stores Windows paths with escaped backslashes, so compare path
    segments instead of raw substrings.
    """
    parts = [p.lower() for p in re.split(r'[\\/]+', entry) if p]
    root_parts = [p.lower() for p in re.split(r'[\\/]+', ROOT) if p]
    return (
        len(parts) > len(root_parts)
        and parts[:len(root_parts)] == root_parts
        and parts[len(root_parts)] == 'build'
    )


def write_args(dst, src, no_neb):
    """Copy a launch arg file, optionally stripping the project's own classpath."""
    with open(src, 'r', encoding='utf-8') as fh:
        lines = fh.read().splitlines()
    if no_neb:
        for i, line in enumerate(lines):
            if line.strip().strip('"') == '-cp' and i + 1 < len(lines):
                raw = lines[i + 1].strip()
                quoted = raw.startswith('"') and raw.endswith('"')
                entries = raw[1:-1].split(';') if quoted else raw.split(';')
                kept = [e for e in entries
                        if not _is_project_classpath_entry(e)]
                print('[no-neb] classpath: %d -> %d entries' % (len(entries), len(kept)),
                      flush=True)
                if quoted:
                    kept = ['"%s"' % ';'.join(kept)]
                lines[i + 1] = ';'.join(kept)
                break
    with open(dst, 'w', encoding='utf-8') as fh:
        fh.write('\n'.join(lines) + '\n')


def copy_if(path, dst):
    try:
        if path and os.path.isfile(path):
            shutil.copy2(path, dst)
    except Exception:
        pass


def run_attempt(test, moddirs, args):
    for run_dir in (CLIENT_DIR, SERVER_DIR):
        lp = os.path.join(run_dir, 'logs', 'latest.log')
        if os.path.exists(lp):
            try:
                os.remove(lp)
            except OSError:
                pass
    crash_before = set(glob.glob(os.path.join(CLIENT_DIR, 'crash-reports', 'crash-*.txt')))

    for side, run_dir in (('client', CLIENT_DIR), ('server', SERVER_DIR)):
        src = os.path.join(TPL_DIR, 'launch-%s.args' % side)
        dst = os.path.join(test.dir, 'launch-%s.args' % side)
        write_args(dst, src, args.no_neb)

    server_log = os.path.join(SERVER_DIR, 'logs', 'latest.log')
    client_log = os.path.join(CLIENT_DIR, 'logs', 'latest.log')

    start = time.time()
    srv_out = open(os.path.join(test.dir, 'server-stdout.log'), 'wb')
    cli_out = open(os.path.join(test.dir, 'client-stdout.log'), 'wb')
    srv = cli = None
    rec = {'verdict': 'ERROR', 'joined': False, 'joined_at': None, 'duration': 0}
    try:
        srv = subprocess.Popen([JAVA, '@' + os.path.join(test.dir, 'launch-server.args')],
                               cwd=SERVER_DIR, stdin=subprocess.PIPE,
                               stdout=srv_out, stderr=subprocess.STDOUT)
        ok, text = wait_for(server_log, SERVER_DONE, args.startup, proc=srv)
        if not ok:
            rec['verdict'] = 'SERVER_FAIL'
            rec['notes'] = 'server did not report "Done (" within %ss; tail=%s' % (
                args.startup, tail(text, 8))
            return rec, text, '', None
        rec['server_start'] = time.time() - start

        cli = subprocess.Popen([JAVA, '@' + os.path.join(test.dir, 'launch-client.args')],
                               cwd=CLIENT_DIR, stdout=cli_out, stderr=subprocess.STDOUT)
        end = time.time() + args.join
        while time.time() < end:
            s_text = read_text(server_log)
            c_text = read_text(client_log)
            if JOIN_LINE in s_text:
                rec['joined'] = True
                rec['joined_at'] = time.time() - start
                break
            if cli.poll() is not None:
                break
            if srv.poll() is not None:
                break
            time.sleep(0.4)

        if not rec['joined']:
            c_text = read_text(client_log)
            s_text = read_text(server_log)
            new_crash = sorted(set(glob.glob(os.path.join(CLIENT_DIR, 'crash-reports',
                                                          'crash-*.txt'))) - crash_before)
            for i, p in enumerate(new_crash):
                copy_if(p, os.path.join(test.dir, 'crash-%d.txt' % (i + 1)))
            if cli.poll() is not None:
                rec['verdict'] = 'CRASH' if new_crash else 'CLIENT_EXITED'
            elif srv.poll() is not None:
                rec['verdict'] = 'SERVER_FAIL'
            else:
                rec['verdict'] = 'NO_JOIN'
            rec['notes'] = 'no join; client alive=%s crash_reports=%d; client tail=%s; server tail=%s' % (
                cli.poll() is None, len(new_crash), tail(c_text, 6), tail(s_text, 4))
            return rec, s_text, c_text, None

        # observe the post-join window; only lines written after the join can be
        # a disconnect caused by this session
        rec['verdict'] = 'PASS'
        join_client_off = len(c_text)
        join_server_off = len(s_text)
        end = time.time() + args.post
        while time.time() < end:
            c_text = read_text(client_log)
            s_text = read_text(server_log)
            c_new = c_text[join_client_off:]
            s_new = s_text[join_server_off:]
            m = CLIENT_DISCONNECT_RE.search(c_new)
            if m:
                rec['verdict'] = 'DISCONNECT'
                rec['disconnect'] = 'client: ' + first_matching_line(c_new, CLIENT_DISCONNECT_RE)
                rec['server_disconnect'] = first_matching_line(s_new, SERVER_DISCONNECT_RE)
                break
            m2 = SERVER_DISCONNECT_RE.search(s_new)
            if m2:
                rec['verdict'] = 'DISCONNECT'
                rec['disconnect'] = 'server: ' + first_matching_line(s_new, SERVER_DISCONNECT_RE)
                rec['client_disconnect'] = first_matching_line(c_new, CLIENT_DISCONNECT_RE)
                break
            if cli.poll() is not None:
                rec['verdict'] = 'CLIENT_EXITED'
                break
            if srv.poll() is not None:
                rec['verdict'] = 'SERVER_FAIL'
                break
            time.sleep(0.5)
        rec['log_tail'] = tail(read_text(client_log), 6)
        return rec, read_text(server_log), read_text(client_log), None
    finally:
        rec['duration'] = time.time() - start
        snap_server = read_text(server_log)
        snap_client = read_text(client_log)
        kill_proc(cli)
        stop_server(srv)
        srv_out.close()
        cli_out.close()
        rec['server_log'] = snap_server
        rec['client_log'] = snap_client


def first_matching_line(text, pattern):
    for ln in text.splitlines():
        if pattern.search(ln):
            return ln.strip()
    return ''


def tail(text, n):
    return ' || '.join(text.splitlines()[-n:])


def run_test(test, moddirs, meta, args):
    client_stems = stems_for(meta, 'client', test.sets['client'])
    server_stems = stems_for(meta, 'server', test.sets['server'])
    test.enabled_jars = {
        'client': sorted(os.path.basename(s) + '.jar' for s in client_stems),
        'server': sorted(os.path.basename(s) + '.jar' for s in server_stems),
    }
    moddirs['client'].apply(client_stems)
    moddirs['server'].apply(server_stems)

    for attempt in range(1, args.attempts + 1):
        kill_stale()
        if port_open():
            wait_port_free(10)
        rec, s_text, c_text, _ = run_attempt(test, moddirs, args)
        test.neb['server'] = test.neb.get('server') or bool(NEB_RE.search(s_text or ''))
        test.neb['client'] = test.neb.get('client') or bool(NEB_RE.search(c_text or ''))
        test.attempts.append(rec)
        with open(os.path.join(test.dir, 'client.log'), 'w', encoding='utf-8') as fh:
            fh.write(c_text or '')
        with open(os.path.join(test.dir, 'server.log'), 'w', encoding='utf-8') as fh:
            fh.write(s_text or '')
        if rec['verdict'] != 'PASS':
            for side, text in (('client', c_text), ('server', s_text)):
                with open(os.path.join(test.dir, '%s-k%d.log' % (side, attempt)),
                          'w', encoding='utf-8') as fh:
                    fh.write(text or '')
        with open(os.path.join(test.dir, 'excerpt-client.txt'), 'w', encoding='utf-8') as fh:
            fh.write(excerpt(c_text or ''))
        with open(os.path.join(test.dir, 'excerpt-server.txt'), 'w', encoding='utf-8') as fh:
            fh.write(excerpt(s_text or ''))
        print('  [%d] %s joined=%s %.0fs' % (attempt, rec['verdict'], rec.get('joined'),
                                             rec.get('duration', 0)), flush=True)
        if rec['verdict'] == 'PASS' and not args.repeat:
            break
        if rec['verdict'] == 'ERROR':
            # harness-level failure, retrying cannot help
            break
        # SERVER_FAIL from a third-party mod is often intermittent (for example
        # better-fabric-console in a dev classpath), so keep retrying it.

    verdicts = [a['verdict'] for a in test.attempts]
    if 'PASS' in verdicts:
        # --repeat runs every attempt, so more than one PASS is still a clean pass
        test.verdict = 'COMPATIBLE' if all(v == 'PASS' for v in verdicts) else 'FLAKY_OK'
    elif verdicts.count('DISCONNECT') >= 2:
        test.verdict = 'CONFLICT'
    elif 'DISCONNECT' in verdicts:
        test.verdict = 'CONFLICT'
    elif 'CRASH' in verdicts:
        test.verdict = 'CRASH'
    elif 'CLIENT_EXITED' in verdicts:
        test.verdict = 'NO_JOIN'
    elif 'SERVER_FAIL' in verdicts:
        test.verdict = 'INVALID'
    else:
        test.verdict = 'NO_JOIN'
    if not args.no_neb and not test.neb.get('server') and not test.neb.get('client'):
        test.verdict = 'INVALID'
    test.write_result()
    print('  => %s' % test.verdict, flush=True)
    return test


# ---------------------------------------------------------------------- plan

def build_plan(meta, only, skip):
    ids = {s: {e['id'] for e in meta[s]} for s in ('client', 'server')}
    union = sorted((ids['client'] | ids['server']) - set(BASELINE))
    if only:
        wanted = [x.strip() for x in only.split(',') if x.strip()]
        missing = [w for w in wanted if w not in union]
        if missing:
            print('unknown ids:', missing, flush=True)
        union = [w for w in wanted if w in union]
    if skip:
        drop = {x.strip() for x in skip.split(',') if x.strip()}
        union = [u for u in union if u not in drop]

    dependents = {}
    for mid in union:
        n = 0
        for side in ('client', 'server'):
            for e in meta[side]:
                if e['id'] == mid:
                    continue
                if mid in e['depends'] or any(
                        p['jar'] == e['jar'] and p['side'] == side
                        for p in meta['provided'].get(mid, [])):
                    if mid in e['depends']:
                        n += 1
        dependents[mid] = n
    return sorted(union, key=lambda m: (dependents.get(m, 0), m))


def main():
    ap = argparse.ArgumentParser(
        formatter_class=argparse.RawDescriptionHelpFormatter,
        description='Per-mod compatibility harness for NotEnoughBandwidth.',
        epilog='examples:\n'
               '  python compat-test/harness.py --dry-run\n'
               '  python compat-test/harness.py --baseline\n'
               '  python compat-test/harness.py --only axiom,dbtools\n'
               '  python compat-test/harness.py --attempts 3 --post 40 --runid full-1')
    ap.add_argument('--only', default='',
                    help='comma separated mod ids to test (default: all)')
    ap.add_argument('--skip', default='',
                    help='comma separated mod ids to skip')
    ap.add_argument('--baseline', action='store_true',
                    help='only run the NEB baseline (no third-party mods)')
    ap.add_argument('--all', action='store_true',
                    help='enable every mod on both sides and run one join test per attempt '
                         '(fast end-to-end check, no per-mod isolation)')
    ap.add_argument('--all-except', default='',
                    help='with --all: comma separated mod ids to leave disabled (bisecting)')
    ap.add_argument('--dry-run', action='store_true',
                    help='print the test plan and exit, without touching mod files')
    ap.add_argument('--attempts', type=int, default=3,
                    help='max attempts per mod (default: 3)')
    ap.add_argument('--startup', type=int, default=180,
                    help='server startup timeout in seconds (default: 180)')
    ap.add_argument('--join', type=int, default=150,
                    help='client join timeout in seconds (default: 150)')
    ap.add_argument('--post', type=int, default=40,
                    help='seconds to observe after the player joined (default: 40)')
    ap.add_argument('--runid', default=time.strftime('run-%Y%m%d-%H%M%S'),
                    help='report sub-directory name under compat-reports/')
    ap.add_argument('--no-neb', action='store_true',
                    help='launch without the project classes on the classpath '
                         '(control run: NEB inactive)')
    ap.add_argument('--repeat', action='store_true',
                    help='run every attempt even after a PASS (flake-rate measurement)')
    ap.add_argument('--java', default='',
                    help='path to java.exe (default: first existing candidate)')
    args = ap.parse_args()

    global JAVA, EXCLUDED
    if args.java:
        if not os.path.isfile(args.java):
            sys.exit('java not found: %s' % args.java)
        JAVA = args.java

    if not os.path.isfile(META):
        sys.exit('missing %s; run: python compat-test/extract.py' % META)
    meta = load_meta()
    if args.all_except:
        EXCLUDED = {x.strip() for x in args.all_except.split(',') if x.strip()}
        known = {e['id'] for s in ('client', 'server') for e in meta[s]}
        unknown = sorted(EXCLUDED - known)
        if unknown:
            print('unknown ids ignored:', unknown, flush=True)
    run_root = os.path.join(REPORT_ROOT, args.runid)

    plan = (['all-mods'] if args.all
            else ['baseline'] if args.baseline
            else build_plan(meta, args.only, args.skip))
    if args.dry_run:
        for i, target in enumerate(plan, 1):
            if target == 'baseline':
                print('%02d baseline: client=%s server=%s' % (i, BASELINE, BASELINE))
                continue
            if target == 'all-mods':
                ids = {s: {e['id'] for e in meta[s]} for s in ('client', 'server')}
                print('%02d all-mods: client=%d ids server=%d ids' % (
                    i, len(ids['client']), len(ids['server'])))
                continue
            sets = enabled_sets(meta, target)
            print('%02d %s' % (i, target))
            print('   client: %s' % sorted(sets['client']))
            print('   server: %s' % sorted(sets['server']))
        print('total %d tests, report root %s' % (len(plan), run_root))
        return

    os.makedirs(run_root, exist_ok=True)
    moddirs = {'client': ModDir(os.path.join(CLIENT_DIR, 'mods')),
               'server': ModDir(os.path.join(SERVER_DIR, 'mods'))}
    print('java:', JAVA, flush=True)
    print('report root:', run_root, flush=True)
    kill_stale()
    tests = []
    validated = {'client': set(), 'server': set()}
    try:
        for i, target in enumerate(plan, 1):
            if target not in ('baseline', 'all-mods'):
                need = []
                for side in ('client', 'server'):
                    if target in {e['id'] for e in meta[side]} and target not in validated[side]:
                        need.append(side)
                if not need:
                    print('[%02d] %s SKIPPED (validated on all sides)' % (i, target), flush=True)
                    tests.append({'seq': i, 'target': target, 'verdict': 'SKIPPED',
                                  'dir': None, 'sides': []})
                    continue
            print('[%02d] %s' % (i, target), flush=True)
            test_target = (None if target == 'baseline'
                           else ALL_MODS if target == 'all-mods' else target)
            t = Test(i, test_target, meta, run_root)
            run_test(t, moddirs, meta, args)
            if t.verdict in ('COMPATIBLE', 'FLAKY_OK'):
                for side in ('client', 'server'):
                    validated[side] |= t.sets[side]
            tests.append({'seq': i, 'target': target, 'verdict': t.verdict,
                          'dir': os.path.relpath(t.dir, ROOT),
                          'sides': (['client', 'server'] if target == 'all-mods'
                                    else [s for s in ('client', 'server')
                                          if target and target in {e['id'] for e in meta[s]}])})
            with open(os.path.join(run_root, 'summary.json'), 'w', encoding='utf-8') as fh:
                json.dump({'runid': args.runid, 'tests': tests}, fh,
                          ensure_ascii=False, indent=1)
    finally:
        moddirs['client'].restore()
        moddirs['server'].restore()
        kill_stale()
        with open(os.path.join(run_root, 'summary.json'), 'w', encoding='utf-8') as fh:
            json.dump({'runid': args.runid, 'tests': tests}, fh,
                      ensure_ascii=False, indent=1)
    print('done; restored all mods', flush=True)


if __name__ == '__main__':
    main()
