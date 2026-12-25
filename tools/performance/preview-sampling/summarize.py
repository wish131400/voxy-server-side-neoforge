"""Aggregate independent per-tile timings, not the mean of per-tile ratios."""
import csv
import math
from collections import Counter, defaultdict
from pathlib import Path
import sys


def summarize(label, mode, rows):
    total = len(rows) * 65**2
    histogram = Counter()
    for row in rows:
        for pair in row['hist'].split():
            distance, n = map(int, pair.split(':'))
            histogram[distance] += n
    assert sum(histogram.values()) == total

    def quantile(q):
        remain = math.ceil(total * q)
        for error, frequency in sorted(histogram.items()):
            remain -= frequency
            if remain <= 0:
                return error

    def add(column):
        return sum(float(r[column]) for r in rows)

    n = len(rows)
    return dict(group=label, mode=mode, tiles=n, base_ms=add('full_ms')/n,
                avg_ms=add('ms')/n, speed=add('full_ms')/add('ms'),
                p95_ms=sorted(float(r['ms']) for r in rows)[math.ceil(.95*n)-1],
                native_batches=add('calls')/n, raw_checks=add('probes')/n, queried=add('sampled')/n,
                mae=add('abs')/total, p95=quantile(.95), p99=quantile(.99),
                p999=quantile(.999), worst=max(histogram), gt16=int(add('gt16')),
                gt1px_pct=add('gt1px')*100/total, water_pct=add('wet')*100/total,
                shore_pct=add('shorewrong')*100/max(1,add('shore')),
                top_pct=add('mat')*100/total, any_field_pct=add('rows_mismatch')*100/total)


def main(root):
    groups = defaultdict(list)
    keys = defaultdict(set)
    for path in sorted(root.glob('rows-*.csv')):
        with path.open(encoding='utf-8') as f:
            for row in csv.DictReader(f):
                mode = int(row['mode'])
                key = tuple(row[c] for c in ('seed','env','x','z','step'))
                assert mode not in keys[key]
                keys[key].add(mode)
                assert sum(int(row[c]) for c in ('resident','interpolated','sampled')) == 66**2
                assert mode not in (2,9) or int(row['rows_mismatch']) == 0
                for label in ('all', row['env'], 'step-'+row['step'], 'resident-'+row['resident'],
                              'depth-'+row['depth'], 'seed-'+row['seed']):
                    groups[label,mode].append(row)
    assert keys and all(v == {2,4,5,6,7,8,9,10} for v in keys.values())
    with (root / 'summary.csv').open('w', encoding='utf-8', newline='') as f:
        writer = None
        for (label, mode), rows in sorted(groups.items()):
            data = summarize(label, mode, rows)
            if writer is None:
                writer = csv.DictWriter(f, fieldnames=list(data))
                writer.writeheader()
            writer.writerow({k: round(v,5) if isinstance(v,float) else v for k,v in data.items()})


if __name__ == '__main__':
    main(Path(sys.argv[1]))
