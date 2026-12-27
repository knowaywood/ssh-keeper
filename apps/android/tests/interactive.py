"""Two interactive loopback shells for the Android service integration test."""
import base64
import hashlib
import pathlib
import socket
import sys
import threading
from concurrent.futures import ThreadPoolExecutor

import paramiko

host = paramiko.RSAKey.generate(2048)
client = None
if len(sys.argv) > 1:
    with open(sys.argv[1], encoding="ascii") as key:
        client = paramiko.Ed25519Key(data=base64.b64decode(key.read().split()[1]))
    certificates = {
        user: base64.b64decode(pathlib.Path(sys.argv[1]).with_name(name).read_text().split()[1])
        for user, name in [("alice", "relay-cert.pub"), ("bob", "id_ed25519-cert.pub")]
    }
    internal = paramiko.RSAKey.generate(2048)


class Shell(paramiko.ServerInterface):
    def __init__(self, transport):
        self.transport = transport
        self.ready = threading.Event()

    def check_global_request(self, kind, msg):
        if kind == "keepalive@jcraft.com":
            print("heartbeat " + self.transport.get_username(), flush=True)
        return False

    def check_auth_publickey(self, username, key):
        if client and client == key and key.public_blob and key.public_blob.key_blob == certificates.get(username):
            return paramiko.AUTH_SUCCESSFUL
        return paramiko.AUTH_FAILED

    def get_allowed_auths(self, username):
        return "publickey" if client else "password"

    def check_channel_direct_tcpip_request(self, chanid, origin, destination):
        if client and destination == ("example.org", 2222):
            return paramiko.OPEN_SUCCEEDED
        return paramiko.OPEN_FAILED_ADMINISTRATIVELY_PROHIBITED

    def check_auth_password(self, username, password):
        if username in ("alice", "bob") and password == "test-" + username:
            return paramiko.AUTH_SUCCESSFUL
        return paramiko.AUTH_FAILED

    def check_channel_request(self, kind, chanid):
        return paramiko.OPEN_SUCCEEDED

    def check_channel_pty_request(self, *args):
        return True

    def check_channel_shell_request(self, channel):
        self.ready.set()
        return True


def handle(sock):
    with paramiko.Transport(sock) as transport:
        transport.add_server_key(internal if isinstance(sock, paramiko.Channel) else host)
        session = Shell(transport)
        transport.start_server(server=session)
        channel = transport.accept(10)
        if channel and client and transport.get_username() == "alice":
            handle(channel)
        elif channel and session.ready.wait(5):
            channel.settimeout(15)
            channel.sendall(transport.get_username().encode() + b"$ ")
            while True:
                data = channel.recv(100)
                if not data:
                    return
                channel.sendall(data)


with socket.socket() as server, ThreadPoolExecutor(2) as pool:
    server.bind(("127.0.0.1", 0))
    server.listen()
    server.settimeout(20)
    print(server.getsockname()[1], flush=True)
    print("SHA256:" + base64.b64encode(hashlib.sha256(host.asbytes()).digest()).decode().rstrip("="), flush=True)
    workers = [pool.submit(handle, server.accept()[0]) for _ in range(1 if client else 2)]
    for task in workers:
        task.result()
