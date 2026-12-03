"""Judge a deterministic partition of the full, original compiler-plugin module."""
import argparse
import csv
import hashlib
import json
import os
from pathlib import Path
import time

from freeze import HERE
from full_witness import run as witness
from judge import judge, read_inputs, sha
from process import logged


FIELDS = ['id','active_id','operator','file','line','column','verdict','basis','evidence']
CANDIDATES = {
    'ComparisonOperator':'ComparisonOperatorTest',
    'FoldedExpression':'FoldedExpressionTest FoldedReturnTest',
    'GainedSmartCasts':'SmartCastControlFlowTest SmartCastEqualityTest',
    'LiteralWhen':'LiteralWhenTest',
    'MixedEnumWhen':'MixedEnumResultTest MixedPropertyWhenTest',
    'MutaktCommandLineProcessor':'PluginLoadTest ExcludedSourcesTest',
    'MutaktCompilerPluginRegistrar':'PluginLoadTest ExcludedSourcesTest',
    'MutaktIrGenerationExtension':'PluginLoadTest ExcludedSourcesTest',
    'MutantCatalog':'MutantCatalogPathTest MutantCatalogTest',
    'MutationCatalogFinalizer':'EmittedMutantsTest',
    'MutationTransformer':'AuditSemanticsTest OperandEvaluationTest',
    'NegateEquality':'NullCheckMutationTest ComparisonOperatorTest',
    'OriginalReachability':'ComparisonReachabilityTest ReachabilityTest',
    'OversizedMethodFallback':'MethodSizeLimitTest FallbackGateReductionTest',
    'RemoveBooleanNegation':'BooleanNegationMutationTest',
    'RemoveUnitCall':'UnitCallMutationTest',
    'ReplaceArithmetic':'ArithmeticMutationTest',
    'ReplaceLogical':'LogicalMutationTest',
    'ReturnOperator':'ReturnMutationTest EquivalentReturnTest',
    'ScopeRecord':'ScopeRecordTest',
    'SmartCasts':'SmartCastControlFlowTest SmartCastEqualityTest',
    'SourceLogicalOperators':'LogicalMutationTest',
    'SuppressedExpressions':'SuppressTest ExcludedSourcesTest',
    'SuspendReturns':'SuspendReturnHolderTest SuspendReturnAbiTest',
    'ValueRelations':'ComparisonReachabilityTest ReachabilityTest',
}


def write_json(p, value):
    temporary = p.with_suffix(p.suffix+'.part')
    temporary.write_text(json.dumps(value,indent=2)+'\n',encoding='utf-8')
    temporary.replace(p)


def write_table(p, rows):
    temporary = p.with_suffix('.part')
    with temporary.open('w',encoding='utf-8',newline='') as stream:
        writer = csv.DictWriter(stream,fieldnames=FIELDS,delimiter='\t',lineterminator='\n')
        writer.writeheader()
        writer.writerows(rows)
    temporary.replace(p)


def next_attempt(parent, name):
    n=1
    while (parent/f'{name}-{n}').exists():
        n+=1
    return parent/f'{name}-{n}'


def export(ws, shard, existing, deadline):
    if existing:
        config = json.loads(existing.read_text(encoding='utf-8'))
    else:
        raw = shard/'exported-inputs.json'
        wrapper = ws/('gradlew.bat' if os.name=='nt' else 'gradlew')
        command = [wrapper, '--no-build-cache','--max-workers=1','--console=plain',
                   '-Porg.gradle.java.installations.fromEnv=JAVA_HOME_17_X64,JAVA_HOME_11_X64',
                   '-I', ws/'gradle/self-mutation.init.gradle','-I',HERE/'export-inputs.init.gradle',
                   '-PselfMutaktVersion=0.2.2-SNAPSHOT','-PselfMutaktRepository='+str(ws/'build/repo'),
                   '-Pmutakt=true','-PcompilerAuditInputs='+str(raw),':compiler-plugin:exportCompilerAuditInputs']
        code = logged(command,ws,{**os.environ,'MUTAKT_MUTANT':''},shard/'export.log',deadline)
        if code:
            raise RuntimeError(f'Gradle input export failed with exit {code}')
        config=json.loads(raw.read_text(encoding='utf-8'))
    coordinator=ws/'audit-output'
    if (coordinator/'build.json').exists() and (coordinator/'catalog.tsv').exists():
        config['binding']={'build':str(coordinator/'build.json'),'catalog':str(coordinator/'catalog.tsv')}
    elif not existing:
        raise ValueError('Expected the completed coordinator provenance and mapped catalog')
    inputs=shard/'inputs.json'
    write_json(inputs,config)
    return inputs


def selected_tests(row, suites):
    source=Path(row['file']).stem
    names=['dev.mutakt.compiler.'+s for s in CANDIDATES[source].split()]
    if not set(names) <= suites.keys():
        raise ValueError(f'Unrecognized original test suite for {source}: {names}')
    return names


def raw_failed_ids(directory):
    with (directory/'report.tsv').open(encoding='utf-8',newline='') as stream:
        [row]=csv.reader(stream,delimiter='\t',quoting=csv.QUOTE_NONE)
    if row[4]!='KILLED' or len(row)<=6:
        raise ValueError('Expected a complete KILLED result and stable test IDs')
    return set(row[6:])


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--workspace',type=Path,required=True)
    parser.add_argument('--output',type=Path,required=True)
    parser.add_argument('--shard',type=int,required=True)
    parser.add_argument('--shards',type=int,required=True)
    parser.add_argument('--wall-minutes',type=float,default=245)
    parser.add_argument('--mode',choices=['adaptive','full'],default='adaptive')
    parser.add_argument('--inputs',type=Path,help='Explicit locally pre-exported Gradle task inputs')
    parser.add_argument('--only-ids',help='Only these canonical numeric IDs; for declared pilot runs')
    args=parser.parse_args()
    if not 0<=args.shard<args.shards or args.wall_minutes<=0:
        parser.error('Invalid shard or time budget')
    started=time.monotonic()
    deadline=started+args.wall_minutes*60
    ws=args.workspace.resolve()
    output=args.output.resolve()
    shard=output/f'shard-{args.shard}'
    shard.mkdir(exist_ok=True,parents=True)
    inputs=export(ws,shard,args.inputs,deadline)
    cfg,fixed,manifest=read_inputs(inputs)
    suites=json.loads((HERE/'tests.json').read_text(encoding='utf-8'))
    all_cases=sum(s['cases'] for s in suites.values())
    if all_cases!=206 or not set(suites)<=set(cfg['classNames']):
        raise ValueError('Unexpected genuine compiler test suites')
    chosen=set(':compiler-plugin#'+str(int(n)) for n in args.only_ids.split(',')) if args.only_ids else None
    pending_file=os.environ.get('MUTAKT_AUDIT_PENDING')
    if pending_file:
        pending=(ws/pending_file).resolve()
        with pending.open(encoding='utf-8-sig',newline='') as stream:
            subset={r['id'] for r in csv.DictReader(stream,delimiter='\t')}
        chosen=subset if chosen is None else chosen & subset
    fields=['id','operator','file','line','column']
    sites=[{**dict(zip(fields,r)),'active_id':cfg['canonicalToActive'][r[0]]} for r in fixed
           if chosen is None or r[0] in chosen]
    if pending_file:
        sites = sites[args.shard::args.shards]
    else:
        sites = [r for r in sites if int(r['id'].split('#')[1]) % args.shards == args.shard]
    plan={'source':'f9702bc2bcb7227174caedba4bb38d2611553afd','frozen_compiler_catalog':manifest['normalizedCatalogSHA256'],
          'coordinator_build':json.loads(Path(cfg['binding']['build']).read_text()) if 'binding' in cfg else None,
          'shard':args.shard,'shards':args.shards,'mode':args.mode,'expected_full_tests':all_cases,
          'production_sites':[dict(r,quick_tests=selected_tests(r,suites)) for r in sites]}
    fingerprint=hashlib.sha256(json.dumps(plan,sort_keys=True).encode()).hexdigest()
    plan_path=shard/'plan.json'
    if plan_path.exists() and json.loads(plan_path.read_text(encoding='utf-8'))!=plan:
        raise ValueError('This directory is already bound to another exact plan')
    write_json(plan_path,plan)
    rows=[]
    for r in sites:
        number=r['id'].split('#')[1]
        path=shard/'sites'/number/'final.json'
        if path.exists():
            cached=json.loads(path.read_text(encoding='utf-8'))
            if cached['plan_sha256']!=fingerprint or any(cached[k]!=v for k,v in r.items()):
                raise ValueError(f'Cached judgment belongs to a different scope: {path}')
            rows.append({k:cached[k] for k in FIELDS})
    done={r['id'] for r in rows}
    table=shard/'verdicts.tsv'
    def checkpoint(reason):
        write_table(table,rows)
        write_json(shard/'progress.json',{'reason':reason,'assigned':len(sites),'completed':len(rows),
                   'pending':[r['id'] for r in sites if r['id'] not in done],
                   'elapsed_seconds':round(time.monotonic()-started,2),'source':plan['source']})
    checkpoint('starting')
    if len(rows)==len(sites):
        checkpoint('completed')
        return
    # Every final survivor comes from the entire original suite through mutakt's own verifier.
    # A smaller group can only prove KILLED after a complete independent active full-suite run
    # reproduces all its failing test identities, bracketed by clean controls in mutakt itself.
    baseline = None
    if args.mode=='adaptive':
        baseline_dir=next_attempt(shard,'whole-baseline')
        try:
            observed = witness(cfg, baseline_dir, '', deadline)
            if observed['passed']==all_cases and observed['failed']==0:
                baseline = observed
            else:
                print(f'Independent control was {observed["passed"]}/{all_cases}; using the packaged full-suite verifier.',flush=True)
        except (RuntimeError, ValueError, OSError) as error:
            print(f'Independent control unavailable ({error}); using the packaged full-suite verifier.',flush=True)
    for r in sites:
        if r['id'] in done:
            continue
        if deadline-time.monotonic()<30:
            checkpoint('time budget')
            return
        n=int(r['id'].split('#')[1])
        site=shard/'sites'/str(n)
        site.mkdir(exist_ok=True,parents=True)
        attempt=next_attempt(site,'attempt')
        attempt.mkdir()
        print(f"Compiler site {r['id']} active {r['active_id']}, {len(rows)}/{len(sites)} complete",flush=True)
        checked={}
        result=None
        try:
            if baseline is not None:
                quick=attempt/'targeted'
                try:
                    rec=judge(inputs,quick,[n],selected_tests(r,suites),deadline=deadline)
                    checked['targeted']=str(quick.relative_to(shard))
                    if rec['verdicts'][r['id']]=='KILLED':
                        expected=raw_failed_ids(quick)
                        active_dir=attempt/'whole-witness'
                        limit=min(deadline,time.monotonic()+max(180,3*baseline['seconds']+90))
                        full=witness(cfg,active_dir,r['active_id'],limit)
                        checked.update(whole_active=str(active_dir.relative_to(shard)),
                                       whole_baseline=str(baseline_dir.relative_to(shard)))
                        if full['passed']+full['failed']==all_cases and expected<=set(full['failed_ids']):
                            result='KILLED'
                            basis='targeted-repeat-controls-and-full-suite-failure-ids'
                except (OSError,RuntimeError,TimeoutError,ValueError) as error:
                    checked['targeted_or_witness_issue']=str(error)
            if result is None:
                full_dir=attempt/'whole-verification'
                rec=judge(inputs,full_dir,[n],deadline=deadline)
                checked['complete_mutakt_verification']=str(full_dir.relative_to(shard))
                result=rec['verdicts'][r['id']]
                basis='full-suite-packaged-mutakt-verifier'
        except TimeoutError:
            write_json(attempt/'partial.json',checked)
            checkpoint('time budget')
            return
        proof=site/'final.json'
        row={**r,'verdict':result,'basis':basis,'evidence':proof.relative_to(output.parent).as_posix()}
        write_json(proof,{**row,'plan_sha256':fingerprint,'runs':checked})
        rows.append(row)
        done.add(r['id'])
        checkpoint('in progress')
        print(f"{r['id']} {result} ({basis})",flush=True)
    checkpoint('completed')


if __name__=='__main__':
    main()
