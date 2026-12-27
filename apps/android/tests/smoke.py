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
    subprocess.run(["javac", "-cp", jar, "-d", tmp, root / "src/Connection.java", root / "src/DynamicForward.java", root / "src/HostTrust.java", root / "src/RemoteFiles.java",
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
    heartbeats = 0

    def check_global_request(self, kind, msg):
        if kind == "keepalive@jcraft.com":
            self.heartbeats += 1
        return False

    def check_auth_publickey(self, username, public):
        if username == "inside" and public == ed_client:
            if require_certificate and (not public.public_blob or public.public_blob.key_blob != ed_certificate):
                return paramiko.AUTH_FAILED
            return paramiko.AUTH_SUCCESSFUL
        if username in ("direct", "gateway") and public == client:
            return paramiko.AUTH_SUCCESSFUL
        return paramiko.AUTH_FAILED

    def get_allowed_auths(self, username):
        return "password,publickey" if username == "gateway" else "publickey"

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
    transport = paramiko.Transport(sock)
    try:
        transport.add_server_key(server_key)
        transport.set_subsystem_handler("sftp", paramiko.SFTPServer, TestDirectory)
        endpoint = RouteServer()
        transport.start_server(server=endpoint)
        channel = transport.accept(10)
        assert channel
        user = transport.get_username()
        if user == "gateway":
            route(channel, internal)
        else:
            data = channel.recv(100)
            channel.sendall(user.encode() + b":" + data)
            channel.shutdown_write()
            channel.recv(1)
            if require_certificate and user == "inside":
                assert endpoint.heartbeats >= 1, "No heartbeat reached the inner SSH session"
        if len(extra) == 1 and user in ("gateway", "inside"):
            assert endpoint.heartbeats >= 2, f"Missing initial or periodic background heartbeat on {user}"
    finally:
        try:
            transport.close()
        except EOFError:
            # The client may have already closed the outer jump channel.
            if not isinstance(sock, paramiko.Channel):
                raise


with tempfile.TemporaryDirectory() as tmp, socket.socket() as listener, ThreadPoolExecutor(3) as pool:
    path = str(pathlib.Path(tmp) / "client.pem")
    internal = ed_key(tmp + "/host")
    ed_client = ed_key(tmp + "/ed")
    subprocess.run(["ssh-keygen", "-q", "-t", "ed25519", "-N", "", "-f", tmp + "/ca"], check=True)
    subprocess.run(["ssh-keygen", "-q", "-s", tmp + "/ca", "-I", "inside", "-n", "inside", tmp + "/ed.pub"], check=True)
    ed_certificate = base64.b64decode(pathlib.Path(tmp, "ed-cert.pub").read_text().split()[1])
    client.write_private_key_file(path, password="test-pass")
    subprocess.run(["javac", "-cp", jar, "-d", tmp, root / "src/Connection.java", root / "src/DynamicForward.java", root / "src/HostTrust.java", root / "src/RemoteFiles.java",
                    root / "tests/TestRoutes.java"], check=True)
    listener.bind(("127.0.0.1", 0))
    listener.listen()
    listener.settimeout(12)
    for extra in ([], [path], [path, tmp + "/ed-cert.pub"]):
        require_certificate = len(extra) == 2
        workers = [pool.submit(lambda: route(listener.accept()[0], key)) for _ in range(2)]
        inner = "SHA256:" + base64.b64encode(hashlib.sha256(internal.asbytes()).digest()).decode().rstrip("=")
        subprocess.run(["java", "-ea", "-Djdk.util.jar.enableMultiRelease=false", "-cp", tmp + ":" + runtime,
                        "io.sshkeeper.mobile.TestRoutes", str(listener.getsockname()[1]), path, fingerprint, inner, tmp + "/ed", *extra],
                       check=True, timeout=35)
        for worker in workers:
            worker.result()
    print("Direct and gateway sessions, encrypted keys, OpenSSH user certificates and independent host pins passed.")


class Advanced(Server):
    def __init__(self, depth):
        self.depth = depth
        self.agent = False
        self.remote = False
        self.first_factor = False

    def get_allowed_auths(self, username):
        if self.depth < 2:
            return "password"
        return "keyboard-interactive" if self.first_factor else "publickey"

    def check_auth_publickey(self, username, public):
        if username == "inner" and public == client:
            self.first_factor = True
            return paramiko.AUTH_PARTIALLY_SUCCESSFUL
        return paramiko.AUTH_FAILED

    def check_auth_interactive(self, username, submethods):
        assert self.first_factor
        return paramiko.InteractiveQuery("Test", "Second factor", ("Verification code: ", False))

    def check_auth_interactive_response(self, responses):
        return paramiko.AUTH_SUCCESSFUL if responses == ["test-code"] else paramiko.AUTH_FAILED

    def check_channel_direct_tcpip_request(self, chanid, origin, destination):
        expected = [("relay.test", 2222), ("target.test", 2200), ("inside.test", 8080)]
        assert destination == expected[self.depth]
        return paramiko.OPEN_SUCCEEDED

    def check_channel_forward_agent_request(self, channel):
        self.agent = True
        return True

    def check_port_forward_request(self, address, port):
        assert (address, port) == ("127.0.0.1", 9234)
        self.remote = True
        return port

    def cancel_port_forward_request(self, address, port):
        self.remote = False


def advanced(sock, depth):
    transport = paramiko.Transport(sock)
    server = Advanced(depth)
    transport.add_server_key(key)
    try:
        transport.start_server(server=server)
        channel = transport.accept(12)
        assert channel
        if depth < 2:
            assert not server.agent
            advanced(channel, depth + 1)
            return
        local = transport.accept(8)
        assert local.recv(1) == bytes([9])
        local.sendall(bytes([10]))
        local.close()
        assert channel.recv(1) == bytes([1]) and server.remote
        remote = transport.open_forwarded_tcpip_channel(("127.0.0.1", 1234), ("127.0.0.1", 9234))
        remote.sendall(bytes([11]))
        assert remote.recv(1) == bytes([12])
        remote.close()
        assert channel.recv(1) == bytes([2]) and not server.remote
        dynamic = transport.accept(8)
        assert dynamic.recv(1) == bytes([13])
        dynamic.sendall(bytes([14]))
        dynamic.close()
        assert channel.recv(1) == bytes([3])
        assert server.agent
        agent = paramiko.agent.AgentSSH()
        agent._connect(transport.open_forward_agent_channel())
        assert [item.asbytes() for item in agent.get_keys()] == [client.asbytes()]
        agent._close()
        channel.sendall(b"complete")
        channel.shutdown_write()
        channel.recv(1)
    finally:
        try:
            transport.close()
        except EOFError:
            pass


with tempfile.TemporaryDirectory() as tmp, socket.socket() as listener, ThreadPoolExecutor(1) as pool:
    path = str(pathlib.Path(tmp) / "client.pem")
    client.write_private_key_file(path, password="test-pass")
    subprocess.run(["javac", "-cp", jar, "-d", tmp, root / "src/Connection.java", root / "src/DynamicForward.java", root / "src/HostTrust.java",
                    root / "src/RemoteFiles.java", root / "tests/TestAdvanced.java"], check=True)
    listener.bind(("127.0.0.1", 0))
    listener.listen()
    listener.settimeout(12)
    worker = pool.submit(lambda: advanced(listener.accept()[0], 0))
    result = subprocess.run(["java", "-ea", "-cp", tmp + ":" + runtime, "io.sshkeeper.mobile.TestAdvanced",
                             str(listener.getsockname()[1]), path], timeout=40)
    worker.result(timeout=5)
    result.check_returncode()
    print("Two gateways, public-key plus MFA, scoped agent and both port directions passed.")
