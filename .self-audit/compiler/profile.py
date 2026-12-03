"""Measure original class-to-gate reachability to prioritize independent verification runs."""
import argparse
from pathlib import Path
import json
import os
import platform
import subprocess
import time
import zipfile

from freeze import HERE
from full_witness import run
from judge import read_inputs


def build_agent(cfg, out):
    classes=out/'agent-classes'
    classes.mkdir(exist_ok=True)
    java=Path(cfg['java'])
    compiler=java.with_name('javac'+java.suffix)
    [asm]=[p for p in cfg['classpath'] if Path(p).name.startswith('kotlin-compiler-embeddable-')]
    subprocess.run([str(compiler),'--release','11','-cp',asm,'-d',str(classes),str(HERE/'TraceAgent.java')],check=True)
    target=out/'gate-trace.jar'
    with zipfile.ZipFile(target,'w') as jar:
        jar.writestr('META-INF/MANIFEST.MF', 'Manifest-Version: 1.0\nPremain-Class: mutaktaudit.TraceAgent\n\n')
        for cf in classes.rglob('*.class'):
            jar.write(cf,str(cf.relative_to(classes)).replace(os.sep,'/'))
    return target


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--inputs',type=Path,required=True)
    parser.add_argument('--out',type=Path,required=True)
    parser.add_argument('--classes',help='Optional original suite class simple names, comma-separated')
    args=parser.parse_args()
    cfg,sites,manifest=read_inputs(args.inputs)
    out=args.out.resolve()
    out.mkdir(exist_ok=True,parents=True)
    agent=build_agent(cfg,out)
    suites=json.loads((HERE/'tests.json').read_text(encoding='utf-8'))
    if args.classes:
        names={'dev.mutakt.compiler.'+n for n in args.classes.split(',')}
        assert names<=suites.keys()
        suites={n:row for n,row in suites.items() if n in names}
    by_active={active.split('#')[1]:name for name,active in cfg['canonicalToActive'].items()}
    measured={}
    for name,suite in sorted(suites.items(),key=lambda x:x[1]['seconds']):
        d=out/name.split('.')[-1]
        if not d.exists():
            run(cfg,d,'',time.monotonic()+1200,[name],agent)
        evidence=json.loads((d/'witness.json').read_text(encoding='utf-8'))
        hits=(d/'hits.tsv').read_text(encoding='utf-8').splitlines()
        skipped=int(platform.system()=='Linux' and name=='dev.mutakt.compiler.ExcludedSourcesTest')
        if evidence['passed']+skipped!=suite['cases'] or evidence['failed']!=0 or not hits or hits[0]!='outer-transforms=1':
            raise ValueError(f'{name} did not provide a complete clean neutral trace')
        canonical={by_active[num] for num in hits[1:]}
        measured[name]={'measured_seconds':evidence['seconds'],'cases':evidence['passed'],'skipped':skipped,
                        'canonical_ids':sorted(canonical,key=lambda s:int(s.split('#')[-1]))}
        # These are prioritization data only. Some emitted gates (e.g. an enum fast path)
        # can be reached only when a mutant is active. The judges never infer a survivor from this file.
        payload={'catalog':manifest['normalizedCatalogSHA256'],'measured_on':platform.system(),'suites':measured}
        temp=out/'profile.part'
        temp.write_text(json.dumps(payload,indent=2)+'\n',encoding='utf-8')
        temp.replace(out/'profile.json')
        print(f'{name} passed {suite["cases"]} with {len(canonical)} visited compiler gates',flush=True)


if __name__=='__main__':
    main()
