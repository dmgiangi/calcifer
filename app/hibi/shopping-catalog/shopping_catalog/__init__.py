"""Generate and validate the Hibi shopping catalog."""
import argparse
import base64
import csv
import fcntl
import importlib.util
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import unicodedata
from datetime import datetime, timezone
from decimal import Decimal
from pathlib import Path
from urllib.error import HTTPError, URLError
from urllib.request import Request, urlopen

ROOT = Path(__file__).resolve().parent.parent
FIELDS = ['source_name', 'product_id', 'status', 'completed_at']
KEY = 'SHOPPING_CATALOG_OPENROUTER_APY_KEY'
SVG_MODEL = 'google/gemini-3.1-flash-lite'
VISION_MODEL = METADATA_MODEL = 'openai/gpt-5.4-mini'

class CatalogError(Exception):
    pass

def git(*args, cwd=None, check=True):
    result = subprocess.run(['git', *map(str, args)], cwd=cwd or ROOT, text=True, capture_output=True)
    if check and result.returncode:
        raise CatalogError('Git operation failed: ' + ' '.join(map(str, args)) + '; ' + result.stderr.strip())
    return result.stdout.strip()

def key_for(name):
    ascii_name = unicodedata.normalize('NFKD', name).encode('ascii', 'ignore').decode().lower()
    key = re.sub(r'[^a-z0-9]+', '-', ascii_name).strip('-')
    if not re.fullmatch(r'[a-z][a-z0-9]*(?:-[a-z0-9]+)*', key):
        raise CatalogError(f'Cannot derive a valid key for {name!r}')
    return key

def read_state(path):
    with path.open(encoding='utf-8', newline='') as stream:
        reader = csv.DictReader(stream)
        if reader.fieldnames != FIELDS:
            raise CatalogError('Invalid CSV header')
        rows = list(reader)
    names, keys = set(), set()
    for row in rows:
        if None in row or not all(isinstance(row.get(f), str) for f in FIELDS):
            raise CatalogError('Malformed CSV row')
        if not row['source_name'].strip() or not re.fullmatch(r'[a-z][a-z0-9]*(?:-[a-z0-9]+)*', row['product_id']):
            raise CatalogError('Invalid source name or product key in CSV')
        if row['source_name'] in names or row['product_id'] in keys:
            raise CatalogError('Duplicate name or key in CSV')
        if row['status'] not in ('pending', 'completed') or (row['status'] == 'completed') != bool(row['completed_at']):
            raise CatalogError('Invalid status or completion time in CSV')
        names.add(row['source_name']); keys.add(row['product_id'])
    return rows

def candidates(root):
    rows = read_state(root / 'processing.csv')
    names = [s.strip() for s in (root / 'product-list.txt').read_text(encoding='utf-8').splitlines() if s.strip()]
    if len(set(names)) != len(names):
        raise CatalogError('Duplicate input row')
    products = json.loads((root / 'products.json').read_text(encoding='utf-8'))['products']
    ids = {p['id'] for p in products}
    by_name = {r['source_name']: r for r in rows}
    reserved = {r['product_id']: r['source_name'] for r in rows}
    pending = []
    for name in names:
        row = by_name.get(name)
        if row and row['status'] == 'completed':
            if row['product_id'] not in ids:
                raise CatalogError(f'Completed product missing from catalog: {name}')
            continue
        product_id = row['product_id'] if row else key_for(name)
        if product_id in ids or (root / 'icons' / (product_id + '.svg')).exists() or (product_id in reserved and reserved[product_id] != name):
            raise CatalogError(f'Product key collision: {product_id}')
        reserved[product_id] = name
        pending.append((name, product_id))
    return rows, pending

def api_request(key, model, content, structured=False):
    payload = {'model': model, 'messages': [{'role': 'user', 'content': content}]}
    if structured:
        payload['response_format'] = {'type': 'json_object'}
    request = Request('https://openrouter.ai/api/v1/chat/completions', data=json.dumps(payload).encode(), headers={'Authorization': 'Bearer ' + key, 'Content-Type': 'application/json'})
    try:
        with urlopen(request, timeout=120) as response:
            result = json.load(response)
        text = result['choices'][0]['message']['content']
        if not isinstance(text, str) or not text.strip():
            raise ValueError('empty response')
        return text
    except (HTTPError, URLError, TimeoutError, OSError, ValueError, KeyError, IndexError, TypeError) as exc:
        # Never include response body, headers, request or exception text: they can contain credentials.
        raise CatalogError(f'OpenRouter request failed ({type(exc).__name__})') from None

def parse_json(raw):
    try:
        value = json.loads(raw)
        if not isinstance(value, dict):
            raise ValueError()
        return value
    except (ValueError, TypeError):
        raise CatalogError('Model returned invalid JSON') from None

def load_validator():
    spec = importlib.util.spec_from_file_location('catalog_validator', ROOT / 'validate.py')
    module = importlib.util.module_from_spec(spec)
    sys.modules[spec.name] = module
    spec.loader.exec_module(module)
    return module

def write_json(path, value):
    path.write_text(json.dumps(value, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')

def svg_prompt(name):
    reference = (ROOT / 'icons' / 'bread-loaf.svg').read_text(encoding='utf-8')
    return f'''Draw a recognizable shopping-list icon for the following product: {name}.
Create an original illustration of this product, not of the reference object below.
Show a single representative object, with its distinctive silhouette and essential
features. Use simple, clean line art that remains legible at 24x24 pixels. Keep
the object centered with a small margin. Use a thin consistent stroke (1.6 units),
rounded ends and joins, and a few clear interior details. Avoid text, background,
decorations, overlapping shapes and excessive detail. Do not draw a generic symbol.

Output only SVG markup. The root must have xmlns="http://www.w3.org/2000/svg",
viewBox="0 0 24 24", fill="none", stroke="currentColor", stroke-width="1.6",
stroke-linecap="round", stroke-linejoin="round". Use only one or more direct
path children, each with a d attribute only. No markdown, groups, other SVG
elements, transforms, styles, fills, extra attributes or comments.

This existing bread icon is an example of the expected SVG syntax, line weight
and visual simplicity; draw the requested product instead:
{reference}'''

def build_candidate(root, candidate, name, product_id, api_key, args, artifacts=None):
    import cairosvg
    validator = load_validator()
    svg = api_request(api_key, args.svg_model, svg_prompt(name))
    if artifacts:
        (artifacts / 'generated.svg').write_text(svg.replace(api_key, '[REDACTED]'), encoding='utf-8')
    icon = candidate / 'icons' / (product_id + '.svg')
    icon.parent.mkdir(exist_ok=True)
    icon.write_text(svg.strip() + '\n', encoding='utf-8')
    try:
        validator.check_svg(icon)
        # currentColor has no host CSS when rendered independently.
        rendered = cairosvg.svg2png(bytestring=icon.read_bytes(), output_width=256, output_height=256, background_color='white')
    except Exception as exc:
        raise CatalogError(f'Invalid or unrenderable SVG ({type(exc).__name__})') from None
    encoded = base64.b64encode(rendered).decode('ascii')
    if artifacts:
        (artifacts / 'preview.png').write_bytes(rendered)
    vision_raw = api_request(api_key, args.vision_model, [{'type': 'text', 'text': 'Identify the object in this small icon without context. Return JSON with an object string and a brief description string.'}, {'type': 'image_url', 'image_url': {'url': 'data:image/png;base64,' + encoded}}], True)
    if artifacts:
        (artifacts / 'vision.json').write_text(vision_raw.replace(api_key, '[REDACTED]'), encoding='utf-8')
    vision = parse_json(vision_raw)
    if not isinstance(vision.get('object'), str) or not vision['object'].strip():
        raise CatalogError('Recognition response has no object')
    prompt = f'''Product: {name!r}. A separate vision model identified the icon as: {json.dumps(vision, ensure_ascii=False)}. Decide whether this is recognizably the same product. Return JSON with fields: recognizable (boolean), it and en (objects with name and optional aliases array), quickQuantities (array of at most 6 distinct objects with positive numeric amount and unit piece or gram). Omit unsuitable presets. Use no other units.'''
    metadata_raw = api_request(api_key, args.metadata_model, prompt, True)
    if artifacts:
        (artifacts / 'metadata.json').write_text(metadata_raw.replace(api_key, '[REDACTED]'), encoding='utf-8')
    metadata = parse_json(metadata_raw)
    if metadata.get('recognizable') is not True:
        raise CatalogError('Icon not recognized as the intended product')
    quantities = metadata.get('quickQuantities', [])
    if not isinstance(quantities, list) or len(quantities) > 6:
        raise CatalogError('Invalid number of quick quantities')
    seen = set()
    try:
        for q in quantities:
            if not isinstance(q, dict) or set(q) != {'amount', 'unit'} or isinstance(q['amount'], bool) or not isinstance(q['amount'], (int, float)) or q['unit'] not in ('piece', 'gram'):
                raise ValueError()
            identity = (Decimal(str(q['amount'])), q['unit'])
            if identity in seen:
                raise ValueError()
            seen.add(identity)
    except (KeyError, ValueError, TypeError):
        raise CatalogError('Invalid or duplicate quick quantities') from None
    data = json.loads((candidate / 'products.json').read_text(encoding='utf-8'))
    product = {'id': product_id, 'iconId': product_id}
    if quantities:
        product['quickQuantities'] = quantities
    data['products'].append(product)
    write_json(candidate / 'products.json', data)
    for lang in ('it', 'en'):
        if not isinstance(metadata.get(lang), dict):
            raise CatalogError('Missing locale metadata')
        path = candidate / 'locales' / (lang + '.json')
        loc = json.loads(path.read_text(encoding='utf-8'))
        loc[product_id] = metadata[lang]
        write_json(path, loc)
    try:
        validator.validate_bundle(candidate)
    except (validator.InvalidBundle, OSError) as exc:
        raise CatalogError('Candidate bundle is invalid: ' + str(exc)) from None
    return vision

def check_worktree():
    branch = git('symbolic-ref', '--quiet', '--short', 'HEAD', check=False)
    if not branch or branch in ('master', 'main'):
        raise CatalogError('Use a dedicated branch, not the default branch or detached HEAD')
    if git('status', '--porcelain', '--untracked-files=all'):
        raise CatalogError('Worktree is dirty; inspect and resolve changes before running')

def run(args):
    common = Path(git('rev-parse', '--path-format=absolute', '--git-common-dir'))
    with (common / 'shopping-catalog-generator.lock').open('a') as lock:
        try:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            raise CatalogError('Another catalog generator is running') from None
        check_worktree()
        key = os.environ.get(KEY, '').strip()
        if not key:
            raise CatalogError(f'Missing environment variable {KEY}')
        rows, pending = candidates(ROOT)
        failures = []
        for name, product_id in pending:
            print(f'Processing {name} ({product_id})', flush=True)
            success = False
            for attempt in range(1, args.attempts + 1):
                artifact_root = ROOT / '.artifacts' / product_id
                artifact_root.mkdir(parents=True, exist_ok=True)
                artifacts = Path(tempfile.mkdtemp(prefix='attempt-', dir=artifact_root))
                print(f'Artifacts: {artifacts}', flush=True)
                write_json(artifacts / 'context.json', {'product': name, 'product_id': product_id, 'attempt': attempt, 'created_at': datetime.now(timezone.utc).isoformat(), 'svg_model': args.svg_model, 'vision_model': args.vision_model, 'metadata_model': args.metadata_model})
                try:
                    with tempfile.TemporaryDirectory(prefix='hibi-catalog-') as tmp:
                        candidate = Path(tmp) / 'bundle'
                        shutil.copytree(ROOT, candidate, ignore=shutil.ignore_patterns('.venv', '.artifacts', '__pycache__', 'history', '.git'))
                        vision = build_candidate(ROOT, candidate, name, product_id, key, args, artifacts)
                        row = next((r for r in rows if r['source_name'] == name), None)
                        if row is None:
                            row = dict(zip(FIELDS, (name, product_id, 'pending', '')))
                            rows.append(row)
                        row.update(status='completed', completed_at=datetime.now(timezone.utc).isoformat())
                        with (candidate / 'processing.csv').open('w', encoding='utf-8', newline='') as stream:
                            writer = csv.DictWriter(stream, fieldnames=FIELDS)
                            writer.writeheader(); writer.writerows(rows)
                        paths = [Path('products.json'), Path('locales/it.json'), Path('locales/en.json'), Path('processing.csv'), Path('icons') / (product_id + '.svg')]
                        check_worktree()
                        for path in paths:
                            (ROOT / path).parent.mkdir(parents=True, exist_ok=True)
                            shutil.copyfile(candidate / path, ROOT / path)
                        git('add', '--', *(ROOT / path for path in paths))
                        git('commit', '-m', f'Add shopping catalog product {product_id}')
                        write_json(artifacts / 'result.json', {'status': 'completed'})
                        print(f'Committed {product_id}; vision identified: {vision["object"]}', flush=True)
                        success = True
                        break
                except CatalogError as exc:
                    write_json(artifacts / 'result.json', {'status': 'failed', 'error': str(exc).replace(key, '[REDACTED]')})
                    if git('status', '--porcelain', '--untracked-files=all'):
                        raise CatalogError('Worktree changed during processing; inspect before restarting') from None
                    print(f'{name}: attempt {attempt} failed: {exc}', file=sys.stderr, flush=True)
            if not success:
                failures.append(name)
        if failures:
            raise CatalogError('Incomplete products: ' + ', '.join(failures))

def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--svg-model', default=SVG_MODEL)
    parser.add_argument('--vision-model', default=VISION_MODEL)
    parser.add_argument('--metadata-model', default=METADATA_MODEL)
    parser.add_argument('--attempts', type=int, default=3)
    args = parser.parse_args()
    if args.attempts < 1:
        parser.error('--attempts must be positive')
    try:
        run(args)
    except (CatalogError, OSError, ValueError) as exc:
        print(f'shopping-catalog: {exc}', file=sys.stderr)
        return 1
    return 0

if __name__ == '__main__':
    sys.exit(main())
