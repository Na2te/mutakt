"""Choose quick suites from measured neutral outer gates. Full adjudication remains unchanged."""
import argparse
import csv
import json
from pathlib import Path
import platform

from freeze import HERE
from lane import selected_tests


# These ranges are on the reviewed, source-hashed MutationTransformer.kt. They rank prechecks
# only. The complete original test suite decides every site that survives a precheck.
TRANSFORMER = [
    (249,'ExcludedSourcesTest SuppressTest'), (294,'SuppressTest SkippedMethodNestedCodeTest'),
    (356,'InitializerMutationTest SuppressTest'),(396,'SkippedMethodNestedCodeTest InitializerMutationTest'),
    (435,'SuppressTest InitializerMutationTest'),(520,'MethodSizeLimitTest FallbackGateReductionTest'),
    (587,'MethodSizeLimitTest OptimizedSizeFallbackTest'),(690,'MethodSizeLimitTest AuditSemanticsTest'),
    (717,'LiteralWhenTest MixedEnumResultTest'),(766,'MixedEnumResultTest SwitchKeyMutationTest'),
    (878,'SwitchKeyMutationTest WhenMutationTest'),(1027,'MixedEnumResultTest MixedPropertyWhenTest'),
    (1086,'FoldedExpressionTest FoldedReturnTest'),(1158,'OperandEvaluationTest UnitCallMutationTest'),
    (1215,'LogicalMutationTest WhenMutationTest'),(1303,'ReturnMutationTest SuspendReturnAbiTest'),
    (1418,'SmartCastControlFlowTest LogicalMutationTest'),(1436,'MutantCatalogTest ScopeRecordTest'),
    (1484,'SmartCastControlFlowTest SmartCastEqualityTest'),(1524,'MutantCatalogTest ScopeRecordTest'),
    (1562,'OperandEvaluationTest UnitCallMutationTest'),(1598,'UnitCallMutationTest'),
]


def quicks(site, suites, reached):
    default=selected_tests(site,suites)
    targets=reached.get(site['id'],set())
    if not targets:
        return default
    if Path(site['file']).stem=='MutationTransformer':
        ranges=[names for start,names in TRANSFORMER if start <= int(site['line'])]
        if ranges:
            default=['dev.mutakt.compiler.'+n for n in ranges[-1].split()]
    rank=lambda name:(suites[name]['seconds'],name)
    preferred=sorted(targets.intersection(default),key=rank)
    rest=sorted(targets,key=rank)
    if preferred:
        # An inexpensive suite can pass through a shared parser without making assertions
        # about it. Keep both relevant suites if both visited this site in the ordinary tests.
        quick=list(preferred)
        if len(quick)==1 and rest and rest[0] not in quick and suites[rest[0]]['seconds']<=4:
            quick.append(rest[0])
        return quick
    if rest:
        return sorted(rest[:2],key=rank)
    return default


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('profile',type=Path)
    parser.add_argument('output',type=Path)
    args=parser.parse_args()
    profile=json.loads(args.profile.read_text(encoding='utf-8'))
    manifest=json.loads((HERE/'manifest.json').read_text(encoding='utf-8'))
    suites=json.loads((HERE/'tests.json').read_text(encoding='utf-8'))
    if profile['catalog']!=manifest['normalizedCatalogSHA256']:
        raise ValueError('Profile belongs to another full compiler build')
    reached={}
    for name,trace in profile['suites'].items():
        if name not in suites or trace['cases']+trace.get('skipped',0)!=suites[name]['cases']:
            raise ValueError('Profile does not cover an ordinary passing suite')
        for canonical in trace['canonical_ids']:
            reached.setdefault(canonical,set()).add(name)
    with (HERE/'catalog.tsv').open(encoding='utf-8',newline='') as stream:
        sites=list(csv.DictReader(stream,delimiter='\t'))
    costs={name:{**row,'seconds':profile['suites'][name]['measured_seconds']} for name,row in suites.items()
           if name in profile['suites']}
    if len(costs)!=len(suites):
        raise ValueError('A distributable profile requires all ordinary suites')
    choices={site['id']:quicks(site,costs,reached) for site in sites}
    baseline=sum(sum(costs[n]['seconds'] for n in selected_tests(site,costs)) for site in sites)
    prioritized=sum(sum(costs[n]['seconds'] for n in choices[site['id']]) for site in sites)
    print(json.dumps({'profiled_suites':len(profile['suites']),'visited_gates':len(reached),'raw_selected_seconds':baseline,
                      'prioritized_selected_seconds':prioritized,'assigned':len(choices)}))
    # Preserve each original passing suite, elapsed time and actually visited fixed site IDs.
    output={'source':'f9702bc2bcb7227174caedba4bb38d2611553afd','measured_on':profile.get('measured_on',platform.system()),
            'compiler_sha256':manifest['compilerSha256'],
            'catalog_sha256':profile['catalog'],'test_inventory':{n.split('.')[-1]:{
                'passed':row['cases'],'failed':0,'skipped':row.get('skipped',0),'seconds':row['measured_seconds'],
                'visited':[int(i.split('#')[1]) for i in row['canonical_ids']]}
                for n,row in sorted(profile['suites'].items())},'quick_suites':{
                i.split('#')[1]:[n.split('.')[-1] for n in names] for i,names in choices.items() if i in reached}}
    args.output.write_text(json.dumps(output,separators=(',',':'))+'\n',encoding='utf-8')


if __name__=='__main__':
    main()
