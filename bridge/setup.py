#!/usr/bin/env python3
"""Laver certifikat og token (kun hvis de mangler) og lægger addonets del i dets ressourcer.

Brug: setup.py <offentlig ip eller domæne> [port]
"""
import hashlib, json, os, pathlib, secrets, ssl, subprocess, sys

CONFIG = pathlib.Path.home() / '.config/labymod-mcp'
RESOURCE = pathlib.Path(__file__).resolve().parent.parent / 'addon/core/src/main/resources/assets/claudebridge/bridge.json'


def main():
    host = sys.argv[1]
    port = int(sys.argv[2]) if len(sys.argv) > 2 else 47823
    os.umask(0o077)
    CONFIG.mkdir(parents=True, exist_ok=True)
    cert, key, config = CONFIG / 'cert.pem', CONFIG / 'key.pem', CONFIG / 'config.json'
    if not cert.exists():
        subprocess.run(['openssl', 'req', '-x509', '-newkey', 'ec', '-pkeyopt', 'ec_paramgen_curve:prime256v1',
                        '-nodes', '-days', '3650', '-subj', '/CN=claude-bridge', '-keyout', key, '-out', cert],
                       check=True, stderr=subprocess.DEVNULL)
    token = json.loads(config.read_text())['token'] if config.exists() else secrets.token_urlsafe(32)
    config.write_text(json.dumps({'port': port, 'token': token}))
    fingerprint = hashlib.sha256(ssl.PEM_cert_to_DER_cert(cert.read_text())).hexdigest()
    RESOURCE.write_text(json.dumps({'host': host, 'port': port, 'token': token, 'fingerprint': fingerprint}))
    print(f'Klar. Addonet forbinder til {host}:{port}. Byg jar\'en igen, hvis noget er ændret.')


main()
