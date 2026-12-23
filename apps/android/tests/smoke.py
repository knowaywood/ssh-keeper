"""Run with Python 3, Paramiko and a JDK after building the APK."""
import base64
import io
import stat
import hashlib
import pathlib
import socket
import subprocess
import tempfile
from concurrent.futures import ThreadPoolExecutor
import paramiko

root = pathlib.Path(__file__).resolve().parents[1]
jar = root.parents[1] / "target/android/jsch.jar"
runtime = str(jar) + ":" + str(jar.with_name("bcprov.jar"))
key = paramiko.RSAKey.generate(2048)
fingerprint = "SHA256:" + base64.b64encode(hashlib.sha256(key.asbytes()).digest()).decode().rstrip("=")
users = []


class Server(paramiko.ServerInterface):
    def check_auth_none(self, username):
        return paramiko.AUTH_SUCCESSFUL if username == "guest" else paramiko.AUTH_FAILED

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
    for attempt in range(6):
        with paramiko.Transport(listener.accept()[0]) as transport:
            transport.add_server_key(key)
            try:
                transport.start_server(server=Server())
                channel = transport.accept(5)
                if channel:
                    channel.sendall(transport.get_username().encode() + b":" + channel.recv(100))
                    channel.shutdown_write()
                    channel.recv(1)
            except (EOFError, paramiko.SSHException):
                if attempt != 5:
                    raise


with tempfile.TemporaryDirectory() as tmp, socket.socket() as listener:
    subprocess.run(["javac", "-cp", jar, "-d", tmp, root / "src/Connection.java", root / "src/RemoteFiles.java",
                    root / "tests/TestShell.java"], check=True)
    listener.bind(("127.0.0.1", 0))
    listener.listen()
    listener.settimeout(10)
    pool = ThreadPoolExecutor(1)
    worker = pool.submit(serve, listener)
    subprocess.run(["java", "-Djdk.util.jar.enableMultiRelease=false", "-cp", tmp + ":" + runtime, "io.sshkeeper.mobile.TestShell",
                    str(listener.getsockname()[1]), fingerprint], check=True, timeout=30)
    worker.result(timeout=5)
    assert users == ["gateway", "alice", "bob", "wrong"], users
    print("Two accounts, shell I/O and rejection before password authentication passed.")

client = paramiko.RSAKey.generate(2048)
def ed_key(path):
    subprocess.run(["ssh-keygen", "-q", "-t", "ed25519", "-N", "test-pass", "-f", path], check=True)
    return paramiko.Ed25519Key.from_private_key_file(path, password="test-pass")


class RouteServer(Server):
    def check_auth_publickey(self, username, public):
        if (username == "direct" and public == client) or (username == "inside" and public == ed_client):
            return paramiko.AUTH_SUCCESSFUL
        return paramiko.AUTH_FAILED

    def get_allowed_auths(self, username):
        return "password" if username == "gateway" else "publickey"

    def check_channel_direct_tcpip_request(self, chanid, origin, destination):
        if destination == ("internal.test", 2222):
            return paramiko.OPEN_SUCCEEDED
        return paramiko.OPEN_FAILED_ADMINISTRATIVELY_PROHIBITED


class TestDirectory(paramiko.SFTPServerInterface):
    def __init__(self, *args, **kwargs):
        super().__init__(*args, **kwargs)
        self.files = {}

    def stat(self, path):
        attrs = paramiko.SFTPAttributes()
        if path == "/":
            attrs.st_mode = stat.S_IFDIR | 0o700
        elif path in self.files:
            attrs.st_mode = stat.S_IFREG | 0o600
            attrs.st_size = len(self.files[path])
            attrs.filename = path[1:]
        else:
            return paramiko.SFTP_NO_SUCH_FILE
        return attrs

    lstat = stat

    def list_folder(self, path):
        return [self.stat(p) for p in self.files]

    def open(self, path, flags, attr):
        handle = paramiko.SFTPHandle(flags)
        if path in self.files:
            handle.readfile = io.BytesIO(self.files[path])
        else:
            handle.writefile = io.BytesIO()
            handle.close = lambda: self.files.update({path: handle.writefile.getvalue()})
        return handle

    def rename(self, oldpath, newpath):
        self.files[newpath] = self.files.pop(oldpath)
        return paramiko.SFTP_OK


def route(sock, server_key):
    with paramiko.Transport(sock) as transport:
        transport.add_server_key(server_key)
        transport.set_subsystem_handler("sftp", paramiko.SFTPServer, TestDirectory)
        transport.start_server(server=RouteServer())
        channel = transport.accept(10)
        assert channel
        if transport.get_username() == "gateway":
            route(channel, internal)
        else:
            channel.sendall(transport.get_username().encode() + b":" + channel.recv(100))
            channel.shutdown_write()
            channel.recv(1)


with tempfile.TemporaryDirectory() as tmp, socket.socket() as listener, ThreadPoolExecutor(3) as pool:
    path = str(pathlib.Path(tmp) / "client.pem")
    internal = ed_key(tmp + "/host")
    ed_client = ed_key(tmp + "/ed")
    client.write_private_key_file(path, password="test-pass")
    subprocess.run(["javac", "-cp", jar, "-d", tmp, root / "src/Connection.java", root / "src/RemoteFiles.java",
                    root / "tests/TestRoutes.java"], check=True)
    listener.bind(("127.0.0.1", 0))
    listener.listen()
    listener.settimeout(12)
    workers = [pool.submit(lambda: route(listener.accept()[0], key)) for _ in range(2)]
    inner = "SHA256:" + base64.b64encode(hashlib.sha256(internal.asbytes()).digest()).decode().rstrip("=")
    subprocess.run(["java", "-ea", "-Djdk.util.jar.enableMultiRelease=false", "-cp", tmp + ":" + runtime,
                    "io.sshkeeper.mobile.TestRoutes", str(listener.getsockname()[1]), path, fingerprint, inner, tmp + "/ed"],
                   check=True, timeout=35)
    for worker in workers:
        worker.result()
    print("Concurrent direct and gateway sessions, encrypted private keys and independent host pins passed.")
