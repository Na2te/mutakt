"""Check the Windows-only test by its actual Jupiter unique ID before assigning a baseline size."""
import argparse
import csv
import json
import os
from pathlib import Path
import platform
import time

from freeze import HERE
from judge import read_inputs
from process import logged

CLASS='dev.mutakt.compiler.ExcludedSourcesTest'
WINDOWS='on Windows the letter case of the excluded directory does not matter'
COMMON=('sources under an excluded directory get no mutants','a directory that only shares the start of the name is not excluded')


def java_id(method):
    return '[engine:junit-jupiter]/[class:'+CLASS+']/[method:'+method+'(java.io.File)]'


def inventory(cfg,suites,destination,deadline,all_tests=False):
    system=platform.system()
    if system not in ('Windows','Linux'):
        raise ValueError('Unreviewed audit platform '+system)
    dest=destination.resolve()
    dest.mkdir(parents=True,exist_ok=False)
    classes=dest/'classes'
    classes.mkdir()
    cp=[s for s in cfg['classpath'] if Path(s).exists()]
    java=Path(cfg['java'])
    env={**os.environ,'MUTAKT_MUTANT':''}
    compiler=[java.with_name('javac'+java.suffix),'-cp',os.pathsep.join(cp),'-d',classes,HERE/'PlatformInventory.java']
    if logged(compiler,cfg['cwd'],env,dest/'javac.log',deadline):
        raise RuntimeError('Unable to compile the Jupiter platform inventory observer')
    suites_file=dest/'suites.txt'
    suites_file.write_text('\n'.join(sorted(suites) if all_tests else [CLASS])+'\n',encoding='utf-8')
    temp=dest/'tmp'
    temp.mkdir()
    table=dest/'actual.tsv'
    cmd=[java,*cfg['jvmArgs'],'-Dmutakt.mutant=','-Djava.io.tmpdir='+str(temp)+os.sep,
         '-Dorg.gradle.test.worker=1','-Dmutakt.worker=1','-cp',os.pathsep.join([str(classes),*cp]),
         'PlatformInventory',suites_file,table]
    if logged(cmd,cfg['cwd'],env,dest/'junit.log',deadline):
        raise RuntimeError('JUnit did not complete the platform inventory')
    with table.open(encoding='utf-8',newline='') as stream:
        roster={row['id']:row['state'] for row in csv.DictReader(stream,delimiter='\t')}
    expected={java_id(name):'SUCCESSFUL' for name in COMMON}
    expected[java_id(WINDOWS)]='SUCCESSFUL' if system=='Windows' else 'SKIPPED'
    if {k:v for k,v in roster.items() if '[class:'+CLASS+']' in k}!=expected:
        raise ValueError('Unexpected platform test status or identity: '+str(roster))
    skipped=[k for k,v in expected.items() if v=='SKIPPED']
    total=sum(row['cases'] for row in suites.values())
    if all_tests:
        if len(roster)!=total or {i for i,s in roster.items() if s!='SUCCESSFUL'}!=set(skipped):
            raise ValueError('The complete test inventory has unexpected IDs/skips/failures')
    report={'system':system,'original_tests':total,'expected_passed':total-len(skipped),'skipped_ids':skipped,
            'observed_test_ids':len(roster),'complete_inventory':all_tests,'excluded_sources':expected}
    (dest/'inventory.json').write_text(json.dumps(report,indent=2)+'\n',encoding='utf-8')
    return report


if __name__=='__main__':
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--inputs',type=Path,required=True)
    parser.add_argument('--out',type=Path,required=True)
    parser.add_argument('--all',action='store_true')
    args=parser.parse_args()
    cfg,_,_=read_inputs(args.inputs)
    suites=json.loads((HERE/'tests.json').read_text(encoding='utf-8'))
    print(json.dumps(inventory(cfg,suites,args.out,time.monotonic()+1800,args.all)))
