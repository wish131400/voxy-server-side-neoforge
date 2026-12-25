"""Offline only: benchmark a copy of the Rust preview kernel, never patch the live mod."""
import argparse
import os
from pathlib import Path
import shutil
import subprocess

HERE = Path(__file__).resolve().parent
SOURCE = HERE.parents[1] / 'rust' / 'vss-native-core'


def inject(path, start, end, substitutions):
    source = path.read_text(encoding='utf-8')
    first = source.index(start)
    last = source.index(end, first)
    variant = source[first:last]
    for before, after, count in substitutions:
        if variant.count(before) != count:
            raise ValueError(f'{path}: unexpected source layout: {before}')
        variant = variant.replace(before, after)
    path.write_text(source[:last] + variant + source[last:], encoding='utf-8')


def prepare(crate):
    crate.mkdir()
    src = crate / 'src'
    shutil.copytree(SOURCE / 'src', src)
    for name in ('Cargo.toml', 'Cargo.lock'):
        shutil.copyfile(SOURCE / name, crate / name)
    inject(src / 'terrain.rs', '    pub fn preview_height(', '    pub fn preview_fluid(', [
        ('fn preview_height(', 'fn uncapped_height(', 1),
        ('let correction = self.graph.preview_correction(self.final_density);', 'let correction = None;', 1),
    ])
    inject(src / 'backend.rs', '    pub fn preview_points(', '    fn prepare_exterior_columns(', [
        ('fn preview_points(', 'fn uncapped_points(', 1),
        ('t.preview_height(', 't.uncapped_height(', 1),
    ])
    # The oracle is a copy of the production scan with only the sign gate undone.
    inject(src / 'terrain.rs', '    pub fn preview_height(', '    pub fn uncapped_height(', [
        ('fn preview_height(', 'fn baseline_height(', 1),
        ('self.graph.raw_positive(self.final_density,', 'self.graph.compute(self.final_density,', 2),
        ('let correction = self.graph.preview_correction(self.final_density);', '', 1),
        (', scratch, correction)', ', Mode::Raw, scratch) > 0.', 2),
    ])
    inject(src / 'backend.rs', '    pub fn preview_points(', '    pub fn uncapped_points(', [
        ('fn preview_points(', 'fn baseline_points(', 1),
        ('t.preview_height(', 't.baseline_height(', 1),
    ])
    # Allow the isolated example to call the same sign gate for probe trials.
    path = src / 'density' / 'preview_sign.rs'
    text = path.read_text(encoding='utf-8')
    for method in ('raw_positive', 'preview_correction'):
        signature = 'pub(crate) fn ' + method + '('
        assert text.count(signature) == 1
        text = text.replace(signature, 'pub fn ' + method + '(')
    path.write_text(text, encoding='utf-8')
    examples = crate / 'examples'
    examples.mkdir()
    for name in ('bench.rs', 'grid.rs', 'check.rs', 'probe.rs'):
        shutil.copyfile(HERE / name, examples / name)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('output', type=Path, help='new empty experiment directory')
    parser.add_argument('--seeds', type=int, nargs='+', default=[-362403, 178907])
    parser.add_argument('--count', type=int, default=16, choices=range(8, 97, 8))
    parser.add_argument('--document', type=Path, help='standalone worldgen JSON including states and colormaps, instead of built-in fixtures')
    args = parser.parse_args()
    source = args.document.resolve(strict=True) if args.document else SOURCE / 'tests/fixtures/worldgen'
    out = args.output.resolve()
    out.mkdir(parents=True, exist_ok=False)
    crate = out / 'core'
    prepare(crate)
    subprocess.run(['cargo', 'build', '--release', '--locked', '--offline', '--example', 'bench', '--example', 'check', '--example', 'probe'],
                   cwd=crate, check=True, env=dict(os.environ, CARGO_TARGET_DIR=str(out / 'target')))
    exe = out / 'target' / 'release' / 'examples' / ('bench.exe' if os.name == 'nt' else 'bench')
    subprocess.run([exe.with_name('check' + exe.suffix)], check=True)
    for seed in args.seeds:
        with (out / f'rows-{seed}.csv').open('xb') as fp:
            subprocess.run([exe, source, str(seed), str(args.count)],
                           check=True, stdout=fp)


if __name__ == '__main__':
    main()
