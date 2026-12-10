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
SVG_MODEL = 'openai/gpt-6.2-sol'
SVG_EFFORT = 'high'
SVG_MAX_TOKENS = 3072
VISION_MODEL = 'openai/gpt-6.1-terra'
REVIEW_MODEL = 'openai/gpt-6.2-sol'
METADATA_MODEL = 'openai/gpt-6.1-terra'

class CatalogError(Exception):
    pass

class RecognitionNeedsReview(CatalogError):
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

def api_request(key, model, content, structured=False, *, effort=None, max_tokens=None):
    payload = {'model': model, 'messages': [{'role': 'user', 'content': content}]}
    if structured:
        payload['response_format'] = {'type': 'json_object'}
    if effort is not None:
        payload['reasoning'] = {'effort': effort}
    if max_tokens is not None:
        payload['max_tokens'] = max_tokens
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
    return f'''Draw one 24 × 24 monochrome outline pictogram for this Hibi shopping catalog item: {name}.

Art direction: a small editorial ink drawing for a recipe index. Give it a warm, matter-of-fact character through simple proportions, gently curved lines where the object calls for them, and a consistent rounded stroke of 1.3 units. Use the loaf below as a reference for simplicity and open space, with the thinner stroke specified here.

Start with the object's most recognizable everyday shape. Choose a front, side, or gentle three-quarter view that makes the shape read immediately. Keep its characteristic proportions and place its visual center in the square. Aim to occupy roughly 16–19 units along the longest dimension, leaving a clear margin around the painted strokes. Draw the main contour as clean, continuous geometry. Add one to three short identifying marks only where they help identify the item. Keep the interior mostly open, with clear gaps between adjacent lines. A natural angle or a slight asymmetry is welcome when it helps show the shape. Give manufactured objects their characteristic straight edges. Use sparse, easy-to-read packaging details such as a recognizable cap, seam, spout, or handle when appropriate.

Choose a single representative item by default. When two or three items form a familiar bunch or cluster that is easier to identify than one alone, draw that small group as one compact composition. Keep at least one item easy to read and leave room between the main contours. Use this only when grouping adds a useful clue.

Check the icon at 24 px: the silhouette should read first and the interior marks should remain distinct. Keep visible cues that help a reader connect the drawing to its label, including when similar products share a silhouette. The app supplies the foreground color and label.

Return one complete raw SVG document. Use this exact root opening tag:
<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.3" stroke-linecap="round" stroke-linejoin="round">
Use only direct <path d="…"/> children. No text, logo, border, background, fills, extra attributes, transforms, comments, XML declaration or Markdown fences.

Style reference:
{reference}'''

def build_candidate(root, candidate, name, product_id, api_key, args, artifacts=None):
    import cairosvg
    validator = load_validator()
    svg = api_request(
        api_key, args.svg_model, svg_prompt(name),
        effort=args.svg_effort,
        max_tokens=SVG_MAX_TOKENS if args.svg_model == SVG_MODEL else None,
    )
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
    preview = {'type': 'image_url', 'image_url': {'url': 'data:image/png;base64,' + encoded}}
    vision_prompt = 'Identify the object in this small icon without context. Return JSON with an object string and a brief description string.'
    vision_raw = api_request(api_key, args.vision_model, [{'type': 'text', 'text': vision_prompt}, preview], True)
    if artifacts:
        (artifacts / 'vision.json').write_text(vision_raw.replace(api_key, '[REDACTED]'), encoding='utf-8')
    vision = parse_json(vision_raw)
    if not isinstance(vision.get('object'), str) or not vision['object'].strip():
        raise CatalogError('Recognition response has no object')
    review_prompt = f'''Review this small pictogram intended to appear beside the shopping-list label {name!r}.
Look at the image. Report its visible cues and the strongest plausible alternative. Use the same rule for every product. The label provides context for using the icon but is not evidence that the icon depicts the product. A previous blind recognition call may be wrong. Treat its report as a hypothesis and compare it with the visible features.
Blind report: {json.dumps(vision, ensure_ascii=False)}
Return JSON with recognition and recognitionReason, plus strongestAlternative when present. Use recognizable if the image identifies the product independently. Use compatible if a visible feature, shape, or arrangement makes this a useful pictogram beside the label, even if a similar product shares the cue. Generic containers or silhouettes without informative cues are uncertain. Use incompatible for a visibly different object or clear conflicting features. In the reason, cite the visible evidence and explain any stronger alternative.'''
    review_raw = api_request(
        api_key, args.review_model, [{'type': 'text', 'text': review_prompt}, preview], True,
        effort='low' if args.review_model == REVIEW_MODEL else None,
        max_tokens=1024 if args.review_model == REVIEW_MODEL else None,
    )
    if artifacts:
        (artifacts / 'review.json').write_text(review_raw.replace(api_key, '[REDACTED]'), encoding='utf-8')
    review = parse_json(review_raw)
    decision = review.get('recognition')
    reason = review.get('recognitionReason')
    if not isinstance(reason, str) or not reason.strip():
        raise CatalogError('Missing reason for icon recognition decision')
    if decision == 'uncertain':
        raise RecognitionNeedsReview('Icon needs human review for recognition')
    if decision == 'incompatible':
        raise CatalogError('Icon is incompatible with the intended product')
    if decision not in ('recognizable', 'compatible'):
        raise CatalogError('Invalid icon recognition decision')
    metadata_prompt = f'''Generate shopping-list catalog metadata for {name!r}. Return JSON with it and en objects, each containing a name and optional aliases in that language, plus optional quickQuantities. Include up to six distinct practical presets in order of usefulness, using only positive numeric amounts in piece or gram. Omit unsuitable presets. Use aliases that refer to the product itself.'''
    metadata_raw = api_request(api_key, args.metadata_model, metadata_prompt, True)
    if artifacts:
        (artifacts / 'metadata.json').write_text(metadata_raw.replace(api_key, '[REDACTED]'), encoding='utf-8')
    metadata = parse_json(metadata_raw)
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
    return vision, decision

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
                write_json(artifacts / 'context.json', {'product': name, 'product_id': product_id, 'attempt': attempt, 'created_at': datetime.now(timezone.utc).isoformat(), 'svg_model': args.svg_model, 'svg_effort': args.svg_effort, 'vision_model': args.vision_model, 'review_model': args.review_model, 'metadata_model': args.metadata_model})
                try:
                    with tempfile.TemporaryDirectory(prefix='hibi-catalog-') as tmp:
                        candidate = Path(tmp) / 'bundle'
                        shutil.copytree(ROOT, candidate, ignore=shutil.ignore_patterns('.venv', '.artifacts', '__pycache__', 'history', '.git'))
                        vision, decision = build_candidate(ROOT, candidate, name, product_id, key, args, artifacts)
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
                        write_json(artifacts / 'result.json', {'status': 'completed', 'recognition': decision})
                        print(f'Committed {product_id}; review: {decision} (blind: {vision["object"]})', flush=True)
                        success = True
                        break
                except RecognitionNeedsReview as exc:
                    write_json(artifacts / 'result.json', {'status': 'needs_review', 'error': str(exc)})
                    print(f'{name}: {exc}', file=sys.stderr, flush=True)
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
    parser.add_argument(
        '--svg-effort', choices=('none', 'low', 'medium', 'high'),
        help='SVG reasoning effort (default: high for GPT-6.2 Sol; otherwise omitted)',
    )
    parser.add_argument('--vision-model', default=VISION_MODEL)
    parser.add_argument('--review-model', default=REVIEW_MODEL)
    parser.add_argument('--metadata-model', default=METADATA_MODEL)
    parser.add_argument('--attempts', type=int, default=3)
    args = parser.parse_args()
    if args.svg_effort is None and args.svg_model == SVG_MODEL:
        args.svg_effort = SVG_EFFORT
    elif args.svg_effort == 'none':
        args.svg_effort = None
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
