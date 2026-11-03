"""Fail-fast laptop prerequisites; no inference substitutes and no model downloads."""
import argparse
import importlib.metadata
import json
from pathlib import Path
import sqlite3
import sys


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--repo', type=Path, default=Path(__file__).resolve().parents[1])
    parser.add_argument('--models', type=Path, required=True)
    parser.add_argument('--db', type=Path)
    parser.add_argument('--report', type=Path)
    args = parser.parse_args()
    repo, models = args.repo.resolve(), args.models.resolve()
    ocr = repo / 'app/src/main/assets/ocr'
    required = [models / 'gemma-4-E2B-it.litertlm'] + [
        models / 'embeddinggemma-300m-onnx' / part for part in
        ('onnx/model.onnx', 'onnx/model.onnx_data', 'tokenizer.json')
    ] + [ocr / name for name in (
        'det.onnx', 'rec.onnx', 'textline_ori.onnx', 'korean_dict.txt',
        'kie_minilm_int8.onnx', 'kie_tokenizer.onnx', 'kie_labels.json',
    )] + [repo / 'app/src/main/assets/cards/cards_seed.json']
    report = {'scope': 'setup only; actual model loading/inference is checked by server',
              'python': sys.executable, 'models': str(models), 'passed': False}
    try:
        missing = [str(path) for path in required if not path.is_file() or path.stat().st_size == 0]
        if missing:
            raise RuntimeError('Required model/data missing:\n' + '\n'.join(missing))
        import litert_lm
        from litert_lm._ffi import _get_lib
        _get_lib()  # Discover missing LiteRT DLLs before starting any server.
        report['litert_lm'] = importlib.metadata.version('litert-lm')
        report['artifacts'] = {str(path): path.stat().st_size for path in required}
        # Only initialize a brand-new demo DB. Never overwrite a user's existing demo DB.
        # Reuse the already computed 1,000 vectors when the cached DB contains exactly the
        # supplied seed IDs. The runtime still verifies each vector's model/text hash.
        if args.db:
            target = args.db.resolve()
            target.parent.mkdir(parents=True, exist_ok=True)
            report['database'] = str(target)
            report['database_initialized'] = False
            cached = repo / 'build/hjp-desktop.db'
            if not target.exists() and cached.is_file() and cached.resolve() != target:
                seed = json.loads((repo / 'app/src/main/assets/cards/cards_seed.json').read_text(encoding='utf-8'))
                seed_ids = {card['id'] for card in seed}
                with sqlite3.connect(cached.resolve().as_uri() + '?mode=ro', uri=True) as source:
                    ids = {row[0] for row in source.execute('SELECT id FROM business_cards')}
                    if ids == seed_ids and len(ids) == 1000:
                        with sqlite3.connect(target) as destination:
                            source.backup(destination)
                        report['database_initialized'] = True
                        report['cache_source'] = str(cached)
            if not target.exists():
                report['note'] = 'No matching 1,000-card cache; server will seed and embed actual data. Allow extra startup time.'
        report['passed'] = True
    except Exception as exc:
        report['error'] = f'{type(exc).__name__}: {exc}'
        raise
    finally:
        if args.report:
            args.report.parent.mkdir(parents=True, exist_ok=True)
            args.report.write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding='utf-8')
        print(json.dumps({key: report.get(key) for key in
                          ('passed', 'python', 'litert_lm', 'database', 'database_initialized', 'note', 'error')
                          if key in report}, ensure_ascii=False), flush=True)


if __name__ == '__main__':
    main()
