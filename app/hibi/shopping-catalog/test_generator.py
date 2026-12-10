import csv
import fcntl
import base64
import io
import json
import os
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import patch

import shopping_catalog as gen

HERE = Path(__file__).parent
SVG = '<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24" fill="none" stroke="currentColor"><path d="M 2 2 L 20 20"/></svg>'
REVIEW = {'recognition': 'recognizable', 'recognitionReason': 'The icon depicts a carrot.'}
META = {'it': {'name': 'Carote'}, 'en': {'name': 'Carrots'}, 'quickQuantities': [{'amount': 500, 'unit': 'gram'}]}

def git(root, *args):
    return subprocess.run(['git', *args], cwd=root, check=True, capture_output=True, text=True).stdout.strip()

class GeneratorTests(unittest.TestCase):
    def setUp(self):
        # Unit tests never use the caller's key or reach OpenRouter, even if a
        # future test accidentally exercises the real request function.
        environment = patch.dict(os.environ, {gen.KEY: 'test-only-key'})
        environment.start()
        self.addCleanup(environment.stop)
        network = patch.object(gen, 'urlopen', side_effect=AssertionError('Network forbidden in tests'))
        network.start()
        self.addCleanup(network.stop)
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.repo = Path(self.tmp.name)
        self.root = self.repo / 'catalog'
        self.root.mkdir()
        shutil.copyfile(HERE / '.gitignore', self.root / '.gitignore')
        (self.root / 'product-list.txt').write_text('Carrots\n', encoding='utf-8')
        (self.root / 'processing.csv').write_text(
            'source_name,product_id,status,completed_at\nCarrots,carrots,pending,\n', encoding='utf-8',
        )
        gen.write_json(self.root / 'products.json', {
            'schemaVersion': 1,
            'products': [{'id': 'bread', 'iconId': 'bread-loaf'}],
        })
        (self.root / 'locales').mkdir()
        gen.write_json(self.root / 'locales/it.json', {'bread': {'name': 'Pane'}})
        gen.write_json(self.root / 'locales/en.json', {'bread': {'name': 'Bread'}})
        (self.root / 'icons').mkdir()
        (self.root / 'icons/bread-loaf.svg').write_text(SVG, encoding='utf-8')
        git(self.repo, 'init', '-q', '-b', 'test-catalog')
        git(self.repo, 'config', 'user.email', 'test@example.invalid')
        git(self.repo, 'config', 'user.name', 'Test')
        git(self.repo, 'add', '.')
        git(self.repo, 'commit', '-qm', 'seed')
        self.args = SimpleNamespace(svg_model=gen.SVG_MODEL, svg_effort=gen.SVG_EFFORT, vision_model='vision', review_model='review', metadata_model='metadata', attempts=1)

    def test_seed_new_item_and_collision(self):
        rows, pending = gen.candidates(self.root)
        self.assertEqual(pending, [('Carrots', 'carrots')])
        with (self.root / 'product-list.txt').open('a') as f: f.write('Pasta\n')
        self.assertEqual(gen.candidates(self.root)[1][-1], ('Pasta', 'pasta'))
        with (self.root / 'product-list.txt').open('a') as f: f.write('Bread\n')
        with self.assertRaisesRegex(gen.CatalogError, 'collision'): gen.candidates(self.root)

    def test_commit_and_restart(self):
        responses = [SVG, json.dumps({'object': 'carrots'}), json.dumps(REVIEW), json.dumps(META)]
        models = []
        validator = gen.load_validator()
        def fake_api(request, timeout):
            payload = json.loads(request.data)
            model = payload['model']
            models.append(model)
            content = payload['messages'][0]['content']
            self.assertNotIn('temperature', payload)
            if model == 'openai/gpt-6.2-sol' and isinstance(content, str):
                self.assertEqual(payload['reasoning'], {'effort': 'high'})
                self.assertEqual(payload['max_tokens'], 3072)
                self.assertIn('small editorial ink drawing', content)
                self.assertIn('stroke-width="1.3"', content)
                self.assertIn('familiar bunch or cluster', content)
                self.assertIn('Carrots', content)
            elif model == 'openai/gpt-6.2-sol':
                self.assertEqual(payload['reasoning'], {'effort': 'low'})
                self.assertIn("shopping-list label 'Carrots'", content[0]['text'])
                self.assertIn('"object": "carrots"', content[0]['text'])
            else:
                self.assertNotIn('reasoning', payload)
            if isinstance(content, list):
                from PIL import Image
                self.assertEqual(payload['response_format'], {'type': 'json_object'})
                if model == 'openai/gpt-6.1-terra':
                    self.assertNotIn('carrot', content[0]['text'].lower())
                encoded = content[1]['image_url']['url'].split(',', 1)[1]
                preview = Image.open(io.BytesIO(base64.b64decode(encoded))).convert('RGB')
                self.assertEqual(preview.getpixel((0, 0)), (255, 255, 255))
            elif model == 'openai/gpt-6.1-terra':
                self.assertEqual(payload['response_format'], {'type': 'json_object'})
                self.assertIn("metadata for 'Carrots'", content)
            response = {'choices': [{'message': {'content': responses.pop(0)}}]}
            return io.BytesIO(json.dumps(response).encode())
        cli = ['shopping-catalog']
        with patch.object(gen, 'ROOT', self.root), patch.object(gen, 'load_validator', return_value=validator), patch.object(gen, 'urlopen', side_effect=fake_api), patch.object(gen.sys, 'argv', cli), patch.dict(os.environ, {gen.KEY: 'secret'}):
            self.assertEqual(gen.main(), 0)
            self.assertEqual(gen.main(), 0)
        self.assertEqual(models, ['openai/gpt-6.2-sol', 'openai/gpt-6.1-terra', 'openai/gpt-6.2-sol', 'openai/gpt-6.1-terra'])
        self.assertEqual(git(self.repo, 'rev-list', '--count', 'HEAD'), '2')
        self.assertEqual(git(self.repo, 'status', '--porcelain'), '')
        self.assertEqual(set(git(self.repo, 'show', '--pretty=format:', '--name-only', 'HEAD').splitlines()), {
            'catalog/products.json', 'catalog/processing.csv', 'catalog/icons/carrots.svg',
            'catalog/locales/en.json', 'catalog/locales/it.json',
        })
        self.assertEqual(gen.candidates(self.root)[1], [])
        self.assertEqual(gen.read_state(self.root / 'processing.csv')[0]['status'], 'completed')
        artifacts = next((self.root / '.artifacts' / 'carrots').iterdir())
        self.assertTrue({'generated.svg', 'preview.png', 'vision.json', 'review.json', 'metadata.json', 'result.json', 'context.json'} <= {p.name for p in artifacts.iterdir()})
        self.assertEqual(json.loads((artifacts / 'result.json').read_text())['status'], 'completed')
        self.assertEqual(json.loads((artifacts / 'context.json').read_text())['svg_effort'], 'high')

    def test_dirty_and_missing_key_do_not_change_files(self):
        with patch.object(gen, 'ROOT', self.root), patch.dict(os.environ, {}, clear=True):
            with self.assertRaisesRegex(gen.CatalogError, gen.KEY): gen.run(self.args)
            (self.repo / 'untracked').write_text('keep')
            with self.assertRaisesRegex(gen.CatalogError, 'dirty'): gen.run(self.args)
            self.assertEqual((self.repo / 'untracked').read_text(), 'keep')

    def test_lock_and_default_branch(self):
        with patch.object(gen, 'ROOT', self.root), patch.dict(os.environ, {gen.KEY: 'secret'}):
            with (self.repo / '.git' / 'shopping-catalog-generator.lock').open('a') as lock:
                fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
                with self.assertRaisesRegex(gen.CatalogError, 'Another'): gen.run(self.args)
            git(self.repo, 'branch', '-m', 'master')
            with self.assertRaisesRegex(gen.CatalogError, 'dedicated'): gen.run(self.args)

    def test_failed_commit_leaves_changes_for_inspection(self):
        hook = self.repo / '.git' / 'hooks' / 'pre-commit'
        hook.write_text('#!/bin/sh\nexit 1\n')
        hook.chmod(0o755)
        validator = gen.load_validator()
        responses = [SVG, json.dumps({'object': 'carrots'}), json.dumps(REVIEW), json.dumps(META)]
        with patch.object(gen, 'ROOT', self.root), patch.object(gen, 'load_validator', return_value=validator), patch.object(gen, 'api_request', side_effect=responses), patch.dict(os.environ, {gen.KEY: 'secret'}):
            with self.assertRaisesRegex(gen.CatalogError, 'inspect'): gen.run(self.args)
            with self.assertRaisesRegex(gen.CatalogError, 'dirty'): gen.run(self.args)
        self.assertIn('processing.csv', git(self.repo, 'status', '--porcelain'))
        self.assertEqual(git(self.repo, 'rev-list', '--count', 'HEAD'), '1')

    def test_no_secret_in_error(self):
        from urllib.error import URLError
        with patch.object(gen, 'urlopen', side_effect=URLError('secret-value')):
            with self.assertRaises(gen.CatalogError) as raised:
                gen.api_request('secret-value', 'model', 'test')
        self.assertNotIn('secret-value', str(raised.exception))

    def test_failed_attempt_artifacts_are_ignored_and_redacted(self):
        validator = gen.load_validator()
        vision = json.dumps({'object': 'unknown', 'description': 'secret-value'})
        meta = json.dumps({'recognition': 'incompatible', 'recognitionReason': 'secret-value'})
        with patch.object(gen, 'ROOT', self.root), patch.object(gen, 'load_validator', return_value=validator), patch.object(gen, 'api_request', side_effect=[SVG, vision, meta]), patch.dict(os.environ, {gen.KEY: 'secret-value'}):
            with self.assertRaisesRegex(gen.CatalogError, 'Incomplete products'): gen.run(self.args)
        artifacts = next((self.root / '.artifacts' / 'carrots').iterdir())
        self.assertEqual(json.loads((artifacts / 'result.json').read_text())['status'], 'failed')
        self.assertTrue((artifacts / 'preview.png').is_file())
        for path in artifacts.glob('*.json'):
            self.assertNotIn('secret-value', path.read_text())
        self.assertEqual(git(self.repo, 'status', '--porcelain'), '')

    def test_generic_icon_waits_for_review_without_retrying(self):
        validator = gen.load_validator()
        self.args.attempts = 3
        responses = [SVG, json.dumps({'object': 'container'}), json.dumps({
            'recognition': 'uncertain', 'recognitionReason': 'The container has no distinctive features.',
        })]
        with patch.object(gen, 'ROOT', self.root), patch.object(gen, 'load_validator', return_value=validator), patch.object(gen, 'api_request', side_effect=responses) as api:
            with self.assertRaisesRegex(gen.CatalogError, 'Incomplete products'):
                gen.run(self.args)
        self.assertEqual(api.call_count, 3)
        artifacts = next((self.root / '.artifacts' / 'carrots').iterdir())
        self.assertEqual(json.loads((artifacts / 'result.json').read_text())['status'], 'needs_review')
        self.assertEqual(gen.read_state(self.root / 'processing.csv')[0]['status'], 'pending')
        self.assertEqual(git(self.repo, 'status', '--porcelain'), '')

    def test_compatible_packaging_can_pass_bundle_validation(self):
        candidate = self.repo / 'candidate'
        shutil.copytree(self.root, candidate)
        vision = json.dumps({'object': 'carton', 'description': 'Gabled top and droplet on the front.'})
        review = {
            'recognition': 'compatible',
            'recognitionReason': 'A gabled carton with a droplet suggests packaged milk.',
        }
        metadata = {
            'it': {'name': 'Latte'},
            'en': {'name': 'Milk'},
            'quickQuantities': [{'amount': 1, 'unit': 'piece'}],
        }
        with patch.object(gen, 'api_request', side_effect=[SVG, vision, json.dumps(review), json.dumps(metadata)]):
            gen.build_candidate(self.root, candidate, 'Milk', 'milk', 'secret', self.args)
        self.assertEqual(json.loads((candidate / 'locales' / 'it.json').read_text())['milk']['name'], 'Latte')

    def test_candidate_rejects_bad_icon_and_duplicate_quantities(self):
        validator = gen.load_validator()
        invalid = [
            (SVG.replace('fill="none"', 'fill="red"'), REVIEW, META),
            (SVG, {**REVIEW, 'recognition': 'incompatible'}, META),
            (SVG, {**REVIEW, 'recognition': 'compatible', 'recognitionReason': ' '}, META),
            (SVG, REVIEW, {**META, 'quickQuantities': [{'amount': 1, 'unit': 'piece'}, {'amount': 1.0, 'unit': 'piece'}]}),
            (SVG, REVIEW, {**META, 'quickQuantities': [{'amount': n, 'unit': 'piece'} for n in range(1, 8)]}),
            (SVG, REVIEW, {**META, 'it': {}}),
        ]
        for svg, review, meta in invalid:
            candidate = self.repo / 'candidate'
            if candidate.exists(): shutil.rmtree(candidate)
            shutil.copytree(self.root, candidate)
            with patch.object(gen, 'load_validator', return_value=validator), patch.object(gen, 'api_request', side_effect=[svg, json.dumps({'object': 'carrots'}), json.dumps(review), json.dumps(meta)]):
                with self.assertRaises(gen.CatalogError): gen.build_candidate(self.root, candidate, 'Carrots', 'carrots', 'secret', self.args)

if __name__ == '__main__': unittest.main()
