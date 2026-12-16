import base64
import importlib.util
from pathlib import Path
import threading
import time

import libtorrent as lt
import pytest
import uvicorn
from fastapi.testclient import TestClient

from msd.context import Context
from msd.server import create_app
from test_github_bridge import FAKE_PAT, _make_mock_github_server
from test_torrent_real import _create_multi_file_torrent, _start_local_seeder

spec = importlib.util.spec_from_file_location('msd_torrent_runner', Path(__file__).resolve().parents[2] / 'github-runner/msd_gh_downloader.py')
runner = importlib.util.module_from_spec(spec)
spec.loader.exec_module(runner)


@pytest.mark.parametrize('source', ['torrent', 'magnet'])
def test_github_selection_dispatch_and_runner_download(source, tmp_path, monkeypatch):
    seed_root = tmp_path / 'seed'
    bundle = _create_multi_file_torrent(seed_root)
    seeder, _handle, peer_port = _start_local_seeder(seed_root, bundle['ti'])
    ctx = Context(token='local-test-token', content_dir=str(tmp_path / 'colab'), start_heartbeat=False, start_memguard=False)
    app = create_app(ctx)
    fake, github = _make_mock_github_server(b'', {})
    ctx.github.api_base = f'http://127.0.0.1:{fake.server_port}'
    http = uvicorn.Server(uvicorn.Config(app, host='127.0.0.1', port=0, log_level='warning'))
    thread = threading.Thread(target=http.run, daemon=True)
    thread.start()
    auth = {'Authorization': 'Bearer local-test-token'}
    client = TestClient(app)
    try:
        url = '/api/v1/inputs/torrent'
        if source == 'torrent':
            submitted = client.post(url+'/upload', headers=auth, files={'file': ('fixture.torrent', bundle['torrent_bytes'])}, data={'torrent_ack': 'true'})
        else:
            submitted = client.post(url+'/magnet', headers=auth, json={'uri': bundle['magnet'], 'torrent_ack': True})
        assert submitted.status_code == 202, submitted.text
        inspected = submitted.json()
        tid = inspected['id']
        if source == 'magnet':
            ctx.torrents.add_peer(tid, '127.0.0.1', peer_port)
            deadline = time.monotonic() + 20
            while inspected['status'] != 'awaiting_selection' and time.monotonic() < deadline:
                time.sleep(0.1)
                inspected = client.get(f'{url}/{tid}', headers=auth).json()
        assert inspected['status'] == 'awaiting_selection'
        video = next(f for f in inspected['files'] if f['filename'] == 'Episode_01.mkv')
        select = dict(file_indices=[video['index']], colab_url='https://colab.example.test', auto_process={})
        # Use the GitHub-specific route. If dispatch is unavailable, do not start Colab's downloader.
        rejected = client.post(f'{url}/{tid}/github-select', headers=auth, json=select)
        assert rejected.status_code == 400
        assert client.get(f'{url}/{tid}', headers=auth).json()['status'] == 'awaiting_selection'
        ctx.github.configure(pat=FAKE_PAT, owner='vtester', repo='dl-repo')
        accepted = client.post(f'{url}/{tid}/github-select', headers=auth, json=select)
        assert accepted.status_code == 202, accepted.text
        record = accepted.json()
        assert record['colab_job_id']
        assert client.get(f'{url}/{tid}', headers=auth).json()['status'] == 'delegated_to_github'
        assert tid not in ctx.torrents._handles
        inputs = github['dispatched'][0]['inputs']
        assert inputs['torrent_selection'] == 'true' and inputs['urls_json'] == '[]'
        assert bundle['magnet'] not in str(inputs) and 'torrent_b64' not in str(inputs)
        path = f"/api/v1/transfers/{inputs['transfer_id']}/torrent-selection"
        assert client.get(path).status_code == 401
        scoped = {'Authorization': 'Bearer '+inputs['transfer_token']}
        descriptor = client.get(path, headers=scoped).json()
        assert [f['path'] for f in descriptor['files']] == ['AnimePack/Episode_01.en.srt', 'AnimePack/Episode_01.mkv']
        if source == 'torrent':
            assert base64.b64decode(descriptor['torrent_b64']) == bundle['torrent_bytes']
        else:
            assert descriptor['magnet'] == bundle['magnet']

        real_session = lt.session
        class LocalSession:
            def __init__(self):
                self.session = real_session({'listen_interfaces': '127.0.0.1:0', 'enable_dht': False, 'enable_lsd': False, 'enable_upnp': False, 'enable_natpmp': False})
            def __getattr__(self, name):
                return getattr(self.session, name)
            def add_torrent(self, params):
                h = self.session.add_torrent(params)
                h.connect_peer(('127.0.0.1', peer_port))
                return h
        monkeypatch.setattr(lt, 'session', LocalSession)
        deadline = time.monotonic() + 10
        while not http.started and time.monotonic() < deadline:
            time.sleep(0.05)
        assert http.started
        port = http.servers[0].sockets[0].getsockname()[1]
        state = runner.run_job(job_id=record['job_id'], urls=[], out_dir=tmp_path/'out',
                               colab_url=f'http://127.0.0.1:{port}', transfer_id=inputs['transfer_id'],
                               transfer_token=inputs['transfer_token'], transfer_mode='direct_colab',
                               torrent_selection=True, enable_git_state=False)
        assert state['workflow_state'] == 'transfer_completed', state.get('error')
        assert [(f['rel_path'], f['sha256']) for f in state['files']] == [
            (f['path'], bundle['hashes'][f['path']]) for f in descriptor['files']]
        batch = ctx.sources.get_batch(record['batch_id'])
        assert len(batch['items']) == 1
        assert batch['items'][0]['external_subtitles'][0]['filename'] == 'Episode_01.en.srt'
    finally:
        http.should_exit = True
        thread.join(timeout=5)
        ctx.github.close()
        fake.shutdown()
        fake.server_close()
        del seeder
