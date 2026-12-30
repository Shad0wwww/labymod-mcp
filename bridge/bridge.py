#!/usr/bin/env python3
"""Holder forbindelsen til Minecraft-klienten. Kører som user-servicen labymod-bridge.

Udadtil: en TLS-port, som addonet ringer ind på og viser sit token.
Indadtil: en unix-socket (kun denne bruger), som MCP-serveren sender kald igennem. JSON, én besked pr. linje.
"""
import collections, hmac, itertools, json, os, pathlib, socket, socketserver, ssl, sys, threading, time

CONFIG = pathlib.Path(os.environ.get('LABYMOD_MCP_CONFIG', pathlib.Path.home() / '.config/labymod-mcp'))
SOCKET = CONFIG / 'bridge.sock'
MAX_LINE = 8 * 1024 * 1024  # skærmbilleder
MAX_HELLO = 4096
MAX_CONNECTIONS = 32
PING_EVERY = 20
READ_TIMEOUT = 60


def log(*text):
    print(*text, flush=True)


class Client:
    """Den ene forbundne Minecraft-klient."""

    def __init__(self, sock, hello):
        self.sock = sock
        self.info = {k: str(hello.get(k, ''))[:64] for k in ('addon', 'minecraft', 'player')}
        self.since = time.time()
        self.pending = {}
        self.ids = itertools.count(1)
        self.lock = threading.Lock()

    def send(self, message):
        data = (json.dumps(message) + '\n').encode()
        with self.lock:
            self.sock.sendall(data)

    def call(self, method, params, timeout):
        number = next(self.ids)
        waiter = {'done': threading.Event()}
        self.pending[number] = waiter
        try:
            self.send({'id': number, 'method': method, 'params': params})
            if not waiter['done'].wait(timeout):
                raise TimeoutError(f'Minecraft svarede ikke inden for {timeout:g} sekunder')
            return waiter['reply']
        finally:
            self.pending.pop(number, None)

    def fail_all(self):
        for waiter in list(self.pending.values()):
            waiter['reply'] = {'error': 'Forbindelsen til Minecraft blev afbrudt'}
            waiter['done'].set()


class State:
    def __init__(self):
        self.client = None
        self.last_seen = None
        self.events = collections.deque(maxlen=1000)
        self.sequence = 0
        self.changed = threading.Condition()

    def add_event(self, kind, text):
        with self.changed:
            self.sequence += 1
            self.events.append({'seq': self.sequence, 'time': time.strftime('%H:%M:%S'), 'event': kind, 'text': text})
            self.changed.notify_all()

    def attach(self, client):
        with self.changed:
            old, self.client = self.client, client
        if old:
            old.sock.close()
        self.add_event('client', f"Minecraft forbandt til bridgen ({client.info['player']}, {client.info['minecraft']})")

    def detach(self, client):
        client.fail_all()
        with self.changed:
            if self.client is not client:
                return
            self.client = None
            self.last_seen = time.time()
        self.add_event('client', 'Minecraft mistede forbindelsen til bridgen')

    def read(self, since, wait, kinds):
        """Hændelser efter `since`. Venter op til `wait` sekunder på den første."""
        end = time.monotonic() + wait
        with self.changed:
            while True:
                found = [e for e in self.events if e['seq'] > since and (not kinds or e['event'] in kinds)]
                left = end - time.monotonic()
                if found or left <= 0:
                    return {'last_seq': self.sequence, 'events': found}
                self.changed.wait(left)


state = State()


class AddonServer(socketserver.ThreadingTCPServer):
    allow_reuse_address = True
    daemon_threads = True
    slots = threading.BoundedSemaphore(MAX_CONNECTIONS)

    def __init__(self, address, token, context):
        self.token, self.context = token, context
        super().__init__(address, AddonHandler)

    def process_request(self, request, address):
        if not self.slots.acquire(blocking=False):
            self.shutdown_request(request)
            return
        super().process_request(request, address)

    def process_request_thread(self, request, address):
        try:
            super().process_request_thread(request, address)
        finally:
            self.slots.release()

    def handle_error(self, request, address):
        pass  # Porten er offentlig, og scannere skal ikke fylde loggen


class AddonHandler(socketserver.BaseRequestHandler):
    def handle(self):
        # Håndtrykket sker her og ikke i accept, så en langsom gæst ikke spærrer for de andre
        self.request.settimeout(10)
        with self.server.context.wrap_socket(self.request, server_side=True) as sock:
            with sock.makefile('rb') as stream:
                hello = json.loads(stream.readline(MAX_HELLO))
                if not hmac.compare_digest(str(hello.get('token', '')).encode(), self.server.token.encode()):
                    log('Afviste en forbindelse med forkert token')
                    return
                sock.settimeout(READ_TIMEOUT)
                client = Client(sock, hello)
                state.attach(client)
                log('Forbundet:', client.info)
                stop = threading.Event()
                threading.Thread(target=self.ping, args=(client, stop), daemon=True).start()
                try:
                    self.receive(client, stream)
                finally:
                    stop.set()
                    state.detach(client)
                    log('Afbrudt:', client.info)

    @staticmethod
    def ping(client, stop):
        while not stop.wait(PING_EVERY):
            try:
                client.send({'type': 'ping'})
            except OSError:
                return

    @staticmethod
    def receive(client, stream):
        while line := stream.readline(MAX_LINE):
            message = json.loads(line)
            if 'id' in message:
                waiter = client.pending.get(message['id'])
                if waiter:
                    waiter['reply'] = message
                    waiter['done'].set()
            elif message.get('type') == 'event':
                state.add_event(str(message.get('event')), str(message.get('text'))[:2000])


class LocalHandler(socketserver.StreamRequestHandler):
    def handle(self):
        request = json.loads(self.rfile.readline(MAX_LINE))
        try:
            reply = {'result': self.answer(request)}
        except Exception as error:
            reply = {'error': str(error) or repr(error)}
        self.wfile.write((json.dumps(reply) + '\n').encode())

    @staticmethod
    def answer(request):
        method, params = request['method'], request.get('params', {})
        client = state.client
        if method == 'bridge.status':
            return {'client_connected': client is not None, 'client': client and client.info,
                    'connected_since': client and time.strftime('%F %T', time.localtime(client.since)),
                    'last_seen': state.last_seen and time.strftime('%F %T', time.localtime(state.last_seen)),
                    'last_seq': state.sequence}
        if method == 'bridge.events':
            return state.read(params.get('since', 0), min(params.get('wait', 0), 60), params.get('kinds'))
        if client is None:
            raise ConnectionError('Minecraft er ikke forbundet til bridgen. Spillet skal være åbent med LabyMod og '
                                  'addonet Claude Bridge slået til')
        reply = client.call(method, params, request.get('timeout', 15))
        if 'error' in reply:
            raise RuntimeError(reply['error'])
        return reply['result']


class LocalServer(socketserver.ThreadingUnixStreamServer):
    daemon_threads = True


def main():
    os.umask(0o077)
    config = json.loads((CONFIG / 'config.json').read_text())
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    context.minimum_version = ssl.TLSVersion.TLSv1_2
    context.load_cert_chain(CONFIG / 'cert.pem', CONFIG / 'key.pem')
    SOCKET.unlink(missing_ok=True)
    local = LocalServer(str(SOCKET), LocalHandler)
    threading.Thread(target=local.serve_forever, daemon=True).start()
    log(f"Lytter på port {config['port']}")
    AddonServer(('0.0.0.0', config['port']), config['token'], context).serve_forever()


if __name__ == '__main__':
    main()
