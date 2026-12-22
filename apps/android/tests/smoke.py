"""Run with Python 3, Paramiko and a JDK after building the APK."""
import base64
import hashlib
import pathlib
import socket
import subprocess
import tempfile
from concurrent.futures import ThreadPoolExecutor
import paramiko

root = pathlib.Path(__file__).resolve().parents[1]
jar = root.parents[1] / "target/android/jsch.jar"
key = paramiko.RSAKey.generate(2048)
fingerprint = "SHA256:" + base64.b64encode(hashlib.sha256(key.asbytes()).digest()).decode().rstrip("=")
users = []


class Server(paramiko.ServerInterface):
    def check_auth_password(self, username, password):
        users.append(username)
        return paramiko.AUTH_SUCCESSFUL if password == "test-" + username else paramiko.AUTH_FAILED

    def check_channel_request(self, kind, chanid):
        return paramiko.OPEN_SUCCEEDED

    def check_channel_pty_request(self, *args):
        return True

    def check_channel_shell_request(self, channel):
        return True


def serve(listener):
    for attempt in range(3):
        with paramiko.Transport(listener.accept()[0]) as transport:
            transport.add_server_key(key)
            try:
                transport.start_server(server=Server())
                channel = transport.accept(5)
                if channel:
                    channel.sendall(users[-1].encode() + b":" + channel.recv(100))
                    channel.shutdown_write()
                    channel.recv(1)
            except (EOFError, paramiko.SSHException):
                if attempt != 2:
                    raise


with tempfile.TemporaryDirectory() as tmp, socket.socket() as listener:
    subprocess.run(["javac", "-cp", jar, "-d", tmp, root / "src/Connection.java",
                    root / "tests/TestShell.java"], check=True)
    listener.bind(("127.0.0.1", 0))
    listener.listen()
    listener.settimeout(10)
    pool = ThreadPoolExecutor(1)
    worker = pool.submit(serve, listener)
    subprocess.run(["java", "-Djdk.util.jar.enableMultiRelease=false", "-cp", tmp + ":" + str(jar), "io.sshkeeper.mobile.TestShell",
                    str(listener.getsockname()[1]), fingerprint], check=True, timeout=30)
    worker.result(timeout=5)
    assert users == ["alice", "bob"], users
    print("Two accounts, shell I/O and rejection before password authentication passed.")
