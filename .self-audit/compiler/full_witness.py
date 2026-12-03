"""Run the packaged TestRunMain over every ordinary compiler candidate class."""
import json
import os
from pathlib import Path
import time
import uuid

from process import logged


def decode(path):
    data = path.read_bytes()
    header, sep, body = data.partition(b'\n')
    numbers = [int(piece) for piece in header.split(b' ')]
    if any(n < 0 for n in numbers):
        raise ValueError('Negative test count')
    if len(numbers) == 2 and numbers[1] == 0 and not sep:
        return {'passed':numbers[0], 'failed':0, 'failed_ids':[]}
    passed, failed, count, size = numbers
    if not sep or failed < count or count < 1 or size != len(body):
        raise ValueError('Incomplete full test result')
    ids = body.decode('utf-8').split('\n')
    if len(ids) != count or len(set(ids)) != count or not all(ids):
        raise ValueError('Invalid full test failure identifiers')
    return {'passed':passed, 'failed':failed, 'failed_ids':ids}


def run(cfg, directory, active, deadline, classes=None, agent=None):
    directory.mkdir(parents=True, exist_ok=False)
    directory = directory.resolve()
    temporary = directory/'tmp'
    temporary.mkdir()
    tests = directory/'tests.txt'
    tests.write_text('\n'.join(classes or cfg['classNames']), encoding='utf-8')
    output = directory/'result.txt'
    token = uuid.uuid4().hex
    # Like the Gradle test task these tests require java.class.path, including its directories,
    # to be visible to in-process Kotlin compilation. A Java argument file only quotes the
    # launcher command; it does not replace java.class.path by a manifest JAR.
    # The mutation task exports the Gradle FileCollection, which includes unbuilt empty source-set
    # directories. ClasspathSnapshot.map drops missing entries and Gradle's test classpath does too.
    # Passing their names to in-process kotlinc creates extra warnings and fails real -Werror tests.
    classpath = [s for s in cfg['classpath'] if Path(s).exists()]
    missing = [s for s in cfg['classpath'] if s not in classpath]
    (directory/'classpath.json').write_text(json.dumps({'present':classpath,'absent':missing},indent=2),encoding='utf-8')
    args = [*cfg['jvmArgs'], '-cp', os.pathsep.join(classpath), '-Dmutakt.mutant='+active,
            '-Dorg.gradle.test.worker=1', '-Dmutakt.worker=1', '-Dmutakt.runId='+token,
            '-Djava.io.tmpdir='+str(temporary)+os.sep, '-Dstdout.encoding=UTF-8', '-Dstderr.encoding=UTF-8',
            '-Dsun.stdout.encoding=UTF-8', '-Dsun.stderr.encoding=UTF-8']
    if agent:
        args.append('-javaagent:'+str(agent)+'='+str(directory/'hits.tsv'))
    args.extend(['dev.mutakt.runner.TestRunMain','--result',str(output),
                 '--test-class-names-file',str(tests), *cfg['selectionArgs']])
    launcher_args = directory/'java.args'
    def quote(s):
        return '"' + s.replace('\\','\\\\').replace('"','\\"') + '"'
    launcher_args.write_text('\n'.join(map(quote, args))+'\n',encoding='utf-8')
    started = time.monotonic()
    env = {**os.environ, 'MUTAKT_MUTANT':active, 'MUTAKT_RUN_ID':token}
    code = logged([cfg['java'],'@'+str(launcher_args)], cfg['cwd'], env, directory/'test.log',deadline)
    if code or not output.exists():
        raise RuntimeError(f'Full suite JVM exit {code}, result file present: {output.exists()}')
    result = {**decode(output), 'active_id':active, 'whole_suite':classes is None,
              'seconds':round(time.monotonic()-started,3), 'jvm_exit':code}
    (directory/'witness.json').write_text(json.dumps(result, indent=2)+'\n', encoding='utf-8')
    return result
