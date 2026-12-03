"""Freeze the reviewed full compiler catalog and exactly the production sources it names."""
import argparse
import csv
import hashlib
import json
from pathlib import Path


HERE = Path(__file__).resolve().parent
EXPECTED_COUNT = 1663


def normalize_catalog(catalog, root):
    entries = []
    hashes = {}
    with catalog.open(encoding='utf-8', newline='') as stream:
        reader = csv.DictReader(stream, delimiter='\t')
        if reader.fieldnames != ['id', 'operator', 'file', 'line', 'column']:
            raise ValueError(f'Unexpected catalog header in {catalog}')
        for row in reader:
            source = Path(row['file']).resolve()
            relative = source.relative_to(root.resolve()).as_posix()
            if not relative.startswith('compiler-plugin/src/main/kotlin/'):
                raise ValueError(f'Unexpected source {relative}')
            if relative not in hashes:
                hashes[relative] = hashlib.sha256(source.read_text(encoding='utf-8').encode('utf-8')).hexdigest()
            entries.append([row['id'], row['operator'], relative, row['line'], row['column']])
    if len(entries) != EXPECTED_COUNT or len({r[0] for r in entries}) != len(entries) or len({tuple(r[1:]) for r in entries}) != len(entries):
        raise ValueError('Wrong site count or repeated mutant ID/source coordinate')
    return entries, hashes


def canonical(entries):
    rows = [['id','operator','file','line','column'], *entries]
    return (''.join('\t'.join(row) + '\n' for row in rows)).encode('utf-8')


def verify(catalog, root):
    entries, hashes = normalize_catalog(catalog, root)
    manifest = json.loads((HERE/'manifest.json').read_text(encoding='utf-8'))
    expected_bytes = (HERE/'catalog.tsv').read_bytes()
    if hashlib.sha256(expected_bytes).hexdigest() != manifest['normalizedCatalogSHA256'] or canonical(entries) != expected_bytes:
        raise ValueError('The freshly compiled catalog differs from the frozen 1,663-site catalog, including IDs')
    if hashes != manifest['productionSourceSha256WithoutCRLF']:
        raise ValueError('At least one production source changed')
    return entries


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('catalog', type=Path)
    parser.add_argument('root', type=Path)
    parser.add_argument('--create', action='store_true')
    args = parser.parse_args()
    if args.create:
        entries, hashes = normalize_catalog(args.catalog, args.root)
        payload = canonical(entries)
        (HERE/'catalog.tsv').write_bytes(payload)
        manifest = {'sourceProduction': '299aa46d668b1c91714bb6da5686ff588b9041d8',
                    'compilerSha256': '524178f96c0a1c6d97ef099e77d8b30c7bdf55cb4c8c89a7cf87831421efa24a',
                    'runnerSha256': '5238f379d370294c51aec6992ceaa1aa3ac2aae2febd26df7a7ab43ac0c2f05e',
                    'runtimeSha256': '2db284ea1bc617a440e2e041c49fb78635841474e17fe9b6bae945ff3b7157f9',
                    'siteCount': len(entries), 'normalizedCatalogSHA256':hashlib.sha256(payload).hexdigest(),
                    'productionSourceSha256WithoutCRLF': dict(sorted(hashes.items()))}
        (HERE/'manifest.json').write_text(json.dumps(manifest, indent=2)+'\n', encoding='utf-8')
    print(len(verify(args.catalog, args.root)))
