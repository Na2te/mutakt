"""Bound an audit subprocess and preserve its output on budget exhaustion."""
import os
import signal
import subprocess
import time


def logged(command, cwd, environment, log, deadline=None):
    remaining = None if deadline is None else max(0, deadline - time.monotonic())
    with log.open('wb') as stream:
        process = subprocess.Popen(list(map(str, command)), cwd=cwd, env=environment, stdout=stream,
                                   stderr=subprocess.STDOUT, start_new_session=os.name == 'posix')
        try:
            return process.wait(timeout=remaining)
        except subprocess.TimeoutExpired:
            if os.name == 'posix':
                os.killpg(process.pid, signal.SIGTERM)
            else:
                process.terminate()
            try:
                process.wait(timeout=8)
            except subprocess.TimeoutExpired:
                if os.name == 'posix':
                    os.killpg(process.pid, signal.SIGKILL)
                else:
                    process.kill()
                process.wait()
            raise TimeoutError(f'Worker deadline reached; see {log}')
