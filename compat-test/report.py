#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Build a Chinese markdown report from a harness run directory.

Usage:
    python compat-test/report.py <runid>
Writes compat-reports/<runid>/report.md.
"""

import json
import os
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(HERE)
REPORT_ROOT = os.path.join(ROOT, 'compat-reports')

VERDICT_CN = {
    'COMPATIBLE': '兼容',
    'FLAKY_OK': '兼容（首次不稳定，重试后进入）',
    'CONFLICT': '冲突',
    'CRASH': '客户端崩溃',
    'NO_JOIN': '无法进入服务器',
    'INVALID': '测试无效（服务端/NEB 未正常加载）',
    'SKIPPED': '跳过（已作为依赖验证）',
}


def read_result(tdir):
    path = os.path.join(tdir, 'result.txt')
    if not os.path.isfile(path):
        return {}
    data = {'attempts': [], 'raw': open(path, encoding='utf-8').read()}
    for line in data['raw'].splitlines():
        if line.startswith('final verdict: '):
            data['verdict'] = line.split(': ', 1)[1]
        elif line.startswith('attempt ') and ': ' in line:
            data['attempts'].append({'verdict': line.split(': ', 1)[1]})
        elif line.startswith('  disconnect: '):
            data['attempts'][-1]['disconnect'] = line.strip()
        elif line.startswith('  notes: '):
            data['attempts'][-1]['notes'] = line.strip()
        elif line.startswith('  client tail: '):
            data['attempts'][-1]['tail'] = line.strip()
        elif ' enabled (' in line:
            side = line.split(' enabled', 1)[0]
            data[side + '_jars'] = line.split(': ', 1)[1]
    return data


def main():
    if len(sys.argv) < 2:
        runs = sorted(os.listdir(REPORT_ROOT)) if os.path.isdir(REPORT_ROOT) else []
        known = '\n  '.join(runs) if runs else '(none)'
        sys.exit('usage: report.py <runid>\nknown runs:\n  ' + known)
    runid = sys.argv[1]
    run_dir = os.path.join(REPORT_ROOT, runid)
    summary_path = os.path.join(run_dir, 'summary.json')
    if not os.path.isfile(summary_path):
        sys.exit('missing %s' % summary_path)
    summary = json.load(open(summary_path, encoding='utf-8-sig'))
    tests = summary.get('tests', [])

    rows, conflicts, oks, skipped, invalid = [], [], [], [], []
    for t in tests:
        verdict = t['verdict']
        data = read_result(os.path.join(ROOT, t['dir'])) if t.get('dir') else {}
        sides = '客户端+服务端' if len(t.get('sides', [])) > 1 else (
            '客户端' if t.get('sides') == ['client'] else
            ('服务端' if t.get('sides') == ['server'] else '-'))
        rows.append((t['seq'], t['target'], sides, verdict, t.get('dir') or '-'))
        item = (t, data)
        if verdict in ('CONFLICT', 'CRASH', 'NO_JOIN'):
            conflicts.append(item)
        elif verdict == 'SKIPPED':
            skipped.append(item)
        elif verdict == 'INVALID':
            invalid.append(item)
        else:
            oks.append(item)

    out = []
    out.append('# NotEnoughBandwidth 模组兼容性测试报告')
    out.append('')
    out.append('- 运行编号：`%s`' % runid)
    out.append('- 报告目录：`%s`' % run_dir)
    out.append('- 被测项目：NotEnoughBandwidth 26.2-1.0.1（MC 26.2 / Fabric Loader 0.19.5）')
    out.append('- 基线模组（每个用例都启用）：NotEnoughBandwidth + fabric-api + fabric-language-kotlin')
    out.append('- 方法：按每个模组 fabric.mod.json 的依赖闭包，启用该模组及其依赖、禁用其余模组；'
               '启动开发服务端，再启动开发客户端并用 quickPlay 进入 127.0.0.1:25565；'
               '服务端日志出现 `DevPlayer joined the game` 视为进入成功，随后观察 40 秒。')
    out.append('- 判定：出现 `Client disconnected with reason` / `Network Protocol Error` / '
               '`Internal Exception` / 服务端 `lost connection` 记为冲突；最多重试 3 次。')
    out.append('')
    out.append('## 一、结论')
    out.append('')
    out.append('- 兼容：%d 项' % len(oks))
    out.append('- 冲突/崩溃/无法进入：%d 项' % len(conflicts))
    out.append('- 无效：%d 项' % len(invalid))
    out.append('- 跳过（已作为其他模组的依赖验证通过）：%d 项' % len(skipped))
    out.append('')
    if conflicts:
        out.append('### 冲突模组')
        out.append('')
        out.append('| 模组 | 存在端 | 判定 | 证据 |')
        out.append('|---|---|---|---|')
        for t, data in conflicts:
            ev = ''
            for a in data.get('attempts', []):
                if a.get('disconnect'):
                    ev = a['disconnect']
                    break
            if not ev:
                for a in data.get('attempts', []):
                    if a.get('notes'):
                        ev = a['notes']
                        break
            ev = ev.replace('|', '/')[:220]
            out.append('| `%s` | %s | %s | %s |' % (
                t['target'], '双端' if len(t.get('sides', [])) > 1 else (
                    '客户端' if t.get('sides') == ['client'] else '服务端'),
                VERDICT_CN.get(t['verdict'], t['verdict']), ev))
        out.append('')

    out.append('## 二、逐模组结果')
    out.append('')
    out.append('| # | 模组 | 存在端 | 判定 | 日志目录 |')
    out.append('|---|---|---|---|---|')
    for seq, target, sides, verdict, tdir in rows:
        out.append('| %d | `%s` | %s | %s | `%s` |' % (
            seq, target, sides, VERDICT_CN.get(verdict, verdict), tdir))
    out.append('')

    if conflicts:
        out.append('## 三、冲突详情')
        out.append('')
        for t, data in conflicts:
            out.append('### %s（%s）' % (t['target'], VERDICT_CN.get(t['verdict'], t['verdict'])))
            out.append('')
            out.append('- 目录：`%s`' % t.get('dir'))
            for side in ('client', 'server'):
                jars = data.get(side + '_jars')
                if jars:
                    out.append('- %s 启用：%s' % (side, jars))
            for i, a in enumerate(data.get('attempts', []), 1):
                out.append('- 第 %d 次：%s' % (i, a.get('verdict')))
                if a.get('disconnect'):
                    out.append('  - %s' % a['disconnect'])
                if a.get('notes'):
                    out.append('  - %s' % a['notes'][:600])
            out.append('')
            out.append('日志摘录（client）：')
            out.append('')
            out.append('```')
            exc = os.path.join(ROOT, t['dir'], 'excerpt-client.txt')
            if os.path.isfile(exc):
                lines = [ln for ln in open(exc, encoding='utf-8').read().splitlines()
                         if any(k in ln.lower() for k in
                                ('disconnect', '网络协议', 'protocol', 'lost connection',
                                 'exception', 'reset'))]
                out.append('\n'.join(lines[:25]) or '(无)')
            else:
                out.append('(无)')
            out.append('```')
            out.append('')
            out.append('日志摘录（server）：')
            out.append('')
            out.append('```')
            exc = os.path.join(ROOT, t['dir'], 'excerpt-server.txt')
            if os.path.isfile(exc):
                lines = [ln for ln in open(exc, encoding='utf-8').read().splitlines()
                         if any(k in ln.lower() for k in
                                ('lost connection', 'joined the game', 'exception', 'error'))]
                out.append('\n'.join(lines[:25]) or '(无)')
            else:
                out.append('(无)')
            out.append('```')
            out.append('')

    path = os.path.join(run_dir, 'report.md')
    with open(path, 'w', encoding='utf-8') as fh:
        fh.write('\n'.join(out) + '\n')
    print(path)
    print('compatible=%d conflict=%d invalid=%d skipped=%d' % (
        len(oks), len(conflicts), len(invalid), len(skipped)))


if __name__ == '__main__':
    main()
