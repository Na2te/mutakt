"""Run an exact subset of compiler sites with the packaged, unmodified mutakt runner."""
import argparse
import csv
import hashlib
import json
import os
from pathlib import Path
import subprocess
import time

from freeze import HERE, canonical as encode_sites, normalize_catalog, verify
from process import logged


def sha(path):
    return hashlib.sha256(Path(path).read_bytes()).hexdigest()


def read_inputs(path):
    config = json.loads(path.read_text(encoding='utf-8'))
    manifest = json.loads((HERE/'manifest.json').read_text(encoding='utf-8'))
    actual_hashes = {'runnerSha256': manifest['runnerSha256'], 'runtimeSha256': manifest['runtimeSha256']}
    if 'binding' in config:
        binding = config['binding']
        rows, sources = normalize_catalog(Path(config['catalog']), Path(config['root']))
        if sources != manifest['productionSourceSha256WithoutCRLF']:
            raise ValueError('Rebuilt compiler production sources differ from the frozen checkout')
        by_active = {r[0]: r for r in rows}
        with Path(binding['catalog']).open(encoding='utf-8', newline='') as stream:
            mapped = [r for r in csv.DictReader(stream, delimiter='\t') if r['id'].startswith(':compiler-plugin#')]
        rows = [[r[k] for k in ('id','operator','file','line','column')] for r in mapped]
        if hashlib.sha256(encode_sites(rows)).hexdigest() != manifest['normalizedCatalogSHA256']:
            raise ValueError('Coordinator reference coordinates differ from the frozen compiler catalog')
        active = {r['id']:r['active_id'] for r in mapped}
        if set(active.values()) != set(by_active) or len(set(active.values())) != len(rows):
            raise ValueError('Active IDs do not map one-to-one')
        for row in rows:
            if row[1:] != by_active[active[row[0]]][1:]:
                raise ValueError(f'Wrong active coordinate for {row[0]}')
        build = json.loads(Path(binding['build']).read_text(encoding='utf-8'))
        if build['source'] != 'f9702bc2bcb7227174caedba4bb38d2611553afd':
            raise ValueError('Unrecognized source revision')
        actual_hashes = {'runnerSha256':build['production_sha256']['runner'], 'runtimeSha256':build['production_sha256']['runtime']}
    else:
        rows = verify(Path(config['catalog']), Path(config['root']))
        active = {r[0]:r[0] for r in rows}
    config['canonicalToActive'] = active
    for prefix, key in [('mutakt-runner-', 'runnerSha256'), ('mutakt-runtime-', 'runtimeSha256')]:
        jars = [p for p in config['runnerClasspath'] if Path(p).name.startswith(prefix)]
        if len(jars) != 1 or sha(jars[0]) != actual_hashes[key]:
            raise ValueError(f'The actual runner classpath contains the wrong {prefix} JAR')
    if config['repeats'] != 2 or config['timeout'] is not None or config['floor'] is not None:
        raise ValueError('Expected the reviewed compiler project verification and timing settings')
    return config, rows, manifest


def judge(inputs, directory, ids, selected=(), forks=1, deadline=None):
    cfg, canonical, manifest = read_inputs(inputs)
    if not ids or len(ids) != len(set(ids)) or forks < 1:
        raise ValueError('Need distinct sites and a positive process count')
    selected_ids = {':compiler-plugin#'+str(n) for n in ids}
    rows = [r for r in canonical if r[0] in selected_ids]
    if len(rows) != len(ids):
        raise ValueError('ID outside the frozen compiler project')
    chosen = list(selected) or cfg['classNames']
    if not set(chosen) <= set(cfg['classNames']) or len(chosen) != len(set(chosen)):
        raise ValueError('Test class outside the ordinary Gradle candidate set')
    directory = directory.resolve()
    directory.mkdir(parents=True, exist_ok=False)
    (directory/'classpath.txt').write_text('\n'.join(cfg['classpath']), encoding='utf-8')
    (directory/'tests.txt').write_text('\n'.join(chosen), encoding='utf-8')
    (directory/'args.txt').write_bytes('\0'.join(cfg['jvmArgs']).encode('utf-8'))
    root = Path(cfg['root'])
    active = cfg['canonicalToActive']
    names_by_active = {active[r[0]]:r[0] for r in rows}
    raw = [['id','operator','file','line','column'], *[[active[r[0]],r[1],(root/r[2]).as_posix(),r[3],r[4]] for r in rows]]
    (directory/'sites.tsv').write_bytes(''.join('\t'.join(r)+'\n' for r in raw).encode('utf-8'))
    args = [cfg['java'],'-Xmx256m','-cp',os.pathsep.join(cfg['runnerClasspath']), 'dev.mutakt.runner.MainKt',
            '--catalog',directory/'sites.tsv','--report',directory/'report.tsv','--failure-log',directory/'failures.tsv',
            '--failure-log-checksum',directory/'failures.sha256','--not-judged',directory/'not-judged.txt',
            '--test-class-names-file',directory/'tests.txt','--classpath-file',directory/'classpath.txt',
            '--jvm-args-file',directory/'args.txt','--java',cfg['java'],'--work-dir',directory/'work','--root-dir',cfg['root'],
            '--gradle-user-home',cfg['gradleHome'],'--max-parallel-forks',str(forks),'--failure-repeats',str(cfg['repeats']),
            '--log-charset',cfg['logCharset'],'--snapshot-max-bytes',str(cfg['maxSnapshotBytes']),
            '--snapshot-max-files',str(cfg['maxSnapshotFiles']),'--fail-on-empty-discovery',str(cfg['emptyIsFailure']).lower(),*cfg['selectionArgs']]
    args = list(map(str,args))
    now = time.time()
    (directory/'command.json').write_text(json.dumps({'cwd':cfg['cwd'],'argv':args,'start':now,'ids':ids,
        'testSelection':list(selected) if selected else 'full','frozenCatalog':manifest['normalizedCatalogSHA256']},indent=2),encoding='utf-8')
    status = logged(args,cfg['cwd'],{**os.environ,'MUTAKT_MUTANT':''},directory/'run.log', deadline)
    if status or (directory/'not-judged.txt').exists():
        raise RuntimeError(f'No valid result in {directory}, runner exit {status}')
    with (directory/'report.tsv').open(encoding='utf-8',newline='') as stream:
        results = list(csv.reader(stream,delimiter='\t',quoting=csv.QUOTE_NONE))
    expected = {r[0]:(r[1],r[2],r[3],r[4]) for r in raw[1:]}
    if len(results) != len(expected) or set(r[0] for r in results) != expected.keys():
        raise RuntimeError(f'Partial/mismatched ID set in {directory}')
    verdicts = {}
    allowed = {'KILLED','SURVIVED','TIMED_OUT','UNSTABLE','CRASHED','UNRESOLVED'}
    for row in results:
        if row[4] not in allowed or (row[1],row[2],row[3],row[5]) != expected[row[0]]:
            raise RuntimeError(f'Unrecognized or mismatched report row {row[:6]}')
        if row[4]=='KILLED' and (len(row)<7 or not row[6].strip()):
            raise RuntimeError('KILLED row without a failed test identifier')
        verdicts[names_by_active[row[0]]] = row[4]
    receipt = {'selection':list(selected) if selected else 'full','catalogSHA256':manifest['normalizedCatalogSHA256'],
               'reportSHA256':sha(directory/'report.tsv'),'exit':status,'seconds':round(time.time()-now,3),'verdicts':verdicts,
               'activeIds':{r[0]:active[r[0]] for r in rows}}
    (directory/'receipt.json').write_text(json.dumps(receipt,indent=2),encoding='utf-8')
    return receipt


if __name__ == '__main__':
    parser=argparse.ArgumentParser()
    parser.add_argument('--inputs',type=Path,required=True)
    parser.add_argument('--out',type=Path,required=True)
    parser.add_argument('--ids',required=True,help='Comma-separated canonical numeric IDs')
    parser.add_argument('--classes',default='',help='Comma-separated exact test classes; omit for full suite')
    parser.add_argument('--forks',type=int,default=1)
    args=parser.parse_args()
    print(json.dumps(judge(args.inputs,args.out,[int(x) for x in args.ids.split(',')],
        [x for x in args.classes.split(',') if x],args.forks),ensure_ascii=False))
