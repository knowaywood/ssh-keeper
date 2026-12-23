"""Two interactive loopback shells for the Android service integration test."""
import base64
import hashlib
import socket
import threading
from concurrent.futures import ThreadPoolExecutor

import paramiko

host = paramiko.RSAKey.generate(2048)


class Shell(paramiko.ServerInterface):
    def __init__(self):
        self.ready = threading.Event()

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
        transport.add_server_key(host)
        session = Shell()
        transport.start_server(server=session)
        channel = transport.accept(10)
        if channel and session.ready.wait(5):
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
    workers = [pool.submit(handle, server.accept()[0]) for _ in range(2)]
    for task in workers:
        task.result()
