"""Run from repository root. Keep host wall time and guest ticks separate."""
import json
import os
from pathlib import Path
import platform
from statistics import median
import subprocess
import tempfile
from time import perf_counter_ns

WARMUP = 500
SAMPLES = 7


def gcdBatch(n):
    total = 0
    for i in range(1, n + 1):
        a, b = i * 37 + 17, i * 13 + 51
        while b:
            a, b = b, a % b
        total += a
    return total


def primes(n):
    count = 0
    for i in range(2, n + 1):
        d = 2
        while d*d <= i and i % d:
            d += 1
        if d*d > i:
            count += 1
    return count


def sieve(n):
    marks = [0] * (n + 1)
    count = 0
    for i in range(2, n + 1):
        if marks[i] == 0:
            count += 1
            for j in range(i*i, n + 1, i):
                marks[j] = 1
    return count


def fib(n):
    return n if n < 2 else fib(n-1) + fib(n-2)


def sortKeys(n):
    data = [0] * 96
    for i in range(n):
        key, j = (i*73 + 29) % 101, i
        while j > 0 and data[j-1] > key:
            data[j] = data[j-1]
            j -= 1
        data[j] = key
    s = 0
    for i in range(n):
        s += data[i] * (i+1)
    return s


class Vec:
    def __init__(self):
        self.x, self.y = 1, 2


def objects(n):
    p = Vec()
    for i in range(n):
        p.x = (p.x + p.y + i) % 997
        p.y = (p.x * 3 + p.y) % 991
    return p.x * 1000 + p.y


def gray(n):
    s = 0
    for i in range(n):
        r, g, b = (i*37+13) % 256, (i*53+17) % 256, (i*7+11) % 256
        s += (77*r + 150*g + 29*b) >> 8
    return s


def motion(n):
    a, b = [0]*256, [0]*256
    for i in range(n):
        a[i], b[i] = (i*37+13) % 256, (i*41+29) % 256
    s = 0
    for i in range(n):
        d = a[i] - b[i]
        if d > 24 or d < -24:
            s += 1
    return s


def blur(n):
    a = [0]*256
    for i in range(n):
        a[i] = (i*37+13) % 256
    s = 0
    for i in range(1, n-1):
        if i % 16 != 0 and i % 16 != 15:
            s += (a[i-1] + 2*a[i] + a[i+1]) >> 2
    return s


# Compile separately from the kernels without LTO so repeated calls remain observable.
DRIVER = r"""
#include <stdio.h>
#include <stdlib.h>
#include <time.h>
typedef unsigned long long W;
static W now(void) {
    struct timespec t;
    if (clock_gettime(CLOCK_MONOTONIC, &t)) exit(2);
    return (W)t.tv_sec * 1000000000ULL + t.tv_nsec;
}
static void bench(const char *name, W (*fn)(W), W n, W expected) {
    for (int i = -WARMUP; i < SAMPLES; i++) {
        W start = now();
        W result = fn(n);
        W elapsed = now() - start;
        if (result != expected) {
            fprintf(stderr, "%s returned %llu, expected %llu\n", name, result, expected);
            exit(3);
        }
        if (i >= 0) printf("%s %llu\n", name, elapsed);
    }
}
"""


def run(cmd):
    return subprocess.check_output(cmd, text=True, timeout=120)


def collect(cmd, cases):
    samples = {key: [] for key in cases}
    for line in run(cmd).splitlines():
        key, ns = line.split()
        samples[key].append(int(ns))
    if any(len(xs) != SAMPLES for xs in samples.values()):
        raise ValueError(f'Incomplete samples: {samples}')
    return samples


def publish(title, unit, cases, data):
    if next(iter(data)) != "C":
        raise ValueError("Expected C as baseline")
    lines = [f'## {title}', '', f'Median / maximum in {unit}. Ratios use median times within this table only.',
             '', '| Workload | n | ' + ' | '.join(data) + ' | ' +
             ' | '.join(f'{lang}/C' for lang in data if lang != 'C') + ' |',
             '|---' + '|---:' * (2 * len(data)) + '|']
    for key, (n, _) in cases.items():
        xs = [rows[key] for rows in data.values()]
        if any(min(row) <= 0 for row in xs):
            raise ValueError(f'Invalid timing for {key}: {xs}')
        cells = [f'{median(row)} / {max(row)}' for row in xs]
        cells.extend(f'{median(row)/median(xs[0]):.2f}x' for row in xs[1:])
        lines.append(f'| {key} | {n} | ' + ' | '.join(cells) + ' |')
    raw = dict(commit=os.getenv('GITHUB_SHA'), title=title, unit=unit,
               inputs_and_expected=cases, samples=data)
    lines.extend(['', '<details><summary>Raw samples in run order</summary>', '',
                  '~~~json', json.dumps(raw), '~~~', '', '</details>', ''])
    summary = '\n'.join(lines) + '\n'
    print(summary)
    if os.getenv('GITHUB_STEP_SUMMARY'):
        with open(os.environ['GITHUB_STEP_SUMMARY'], 'a') as out:
            out.write(summary)


def main():
    from workloads import C, references
    cases = references()
    cc = os.getenv('CC', 'cc')
    print(run([cc, '--version']).splitlines()[0], run(['java', '--version']).splitlines()[0],
          platform.python_version())
    args = ['java', 'tests/HostBench.java', str(WARMUP), str(SAMPLES)]
    driver = DRIVER + 'int main(void) {\n'
    for name, (n, expected) in cases.items():
        args.extend([name, str(n), str(expected)])
        driver += f'extern W virel_u64_1_{name}(W);\n'
        driver += f'bench("{name}", virel_u64_1_{name}, {n}, {expected});\n'
    with tempfile.TemporaryDirectory() as tmp:
        src, main_c, exe = [Path(tmp)/s for s in ('kernels.c', 'main.c', 'bench')]
        src.write_text(C)
        main_c.write_text(driver + 'return 0; }\n')
        run([cc, '-O3', '-fno-lto', f'-DWARMUP={WARMUP}', f'-DSAMPLES={SAMPLES}',
             src, main_c, '-o', exe])
        data = {'C': collect([exe], cases), 'Java': collect(args, cases), 'Python': {}}
    for key, (n, expected) in cases.items():
        fn = globals()[key]
        samples = data['Python'][key] = []
        for i in range(-WARMUP, SAMPLES):
            start = perf_counter_ns()
            result = fn(n)
            elapsed = perf_counter_ns() - start
            if result != expected:
                raise ValueError((key, result, expected))
            if i >= 0:
                samples.append(elapsed)
    publish(f'Host {platform.machine()} after {WARMUP} warmups', 'ns', cases, data)


if __name__ == '__main__':
    main()
