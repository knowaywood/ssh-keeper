package io.sshkeeper.mobile;

import java.util.Arrays;

public class TestConfig {
    public static void main(String[] args) {
        SshConfig c = new SshConfig("Host dev other\nHostName BOX\nUser Alice\nPort=2222\n"
            + "Host lab\nHostName box\nUser bob\nPort 2222\nServerAliveInterval 0\nServerAliveCountMax 4\n"
            + "Host *\nUser ignore\nHost proxy\nUser root\nProxyJump relay\nHost bad\nUser a\nPort 99999");
        assert c.entries.size() == 3 && c.skipped == 3;
        assert c.entries.containsKey("Alice@box:2222");
        SshConfig.Entry entry = c.entries.get("bob@box:2222");
        assert entry.interval == 0 && entry.misses == 4;
        entry.alias = "foo\nProxyCommand dangerous";
        String output = SshConfig.export(Arrays.asList(entry));
        assert !output.contains("ProxyCommand");
        assert new SshConfig(output).entries.containsKey(entry.id());
        SshConfig via = new SshConfig("Host dest\nUser dev\nProxyJump relay\nHost relay\nUser me\nPort 2200");
        assert via.entries.size() == 2;
        assert via.entries.get("dev@dest:22").jump.equals("me@relay:2200");
        for (SshConfig.Entry item : via.entries.values()) { item.interval = 20; item.misses = 3; }
        String rendered = SshConfig.export(Arrays.asList(via.entries.get("dev@dest:22"), via.entries.get("me@relay:2200")));
        assert new SshConfig(rendered).entries.get("dev@dest:22").jump.equals("me@relay:2200");
        assert new SshConfig("Host dest\nUser dev\nProxyJump missing").entries.isEmpty();
        SshConfig cn = new SshConfig("Host 一号机\nUser bob\nHostName 127.0.0.1\nPort 6001\nProxyJump 自变量\n"
            + "Host 自变量\nHostName relay.test\nUser alice\nIdentityFile \"~/.ssh/test key\"\nTCPKeepAlive no\n"
            + "Host 自变量\n CertificateFile \"~/.ssh/test # cert.pub\" # certificate");
        assert cn.entries.size() == 2;
        for (SshConfig.Entry item : cn.entries.values()) { item.interval = 60; item.misses = 3; }
        SshConfig round = new SshConfig(SshConfig.export(new java.util.ArrayList<>(cn.entries.values())));
        assert round.entries.get("bob@127.0.0.1:6001").alias.equals("一号机");
        assert round.entries.get("bob@127.0.0.1:6001").jump.equals("alice@relay.test:22");
        assert !round.entries.get("alice@relay.test:22").tcp;
        assert round.entries.get("alice@relay.test:22").identity.equals("~/.ssh/test key");
        assert round.entries.get("alice@relay.test:22").certificate.equals("~/.ssh/test # cert.pub");
        assert !SshConfig.safePath("file\nProxyCommand bad");
        SshConfig complex = new SshConfig("Include config.d/*.conf\nHost final alternate\n HostName localhost\n"
            + " User bob\n ProxyJump edge,relay\nMatch originalhost final user bob\n Port 6001\n"
            + "Match final originalhost alternate\n Port 6001\nHost *\n ServerAliveCountMax 4\n",
            java.util.Collections.singletonMap("config.d/hosts.conf",
                "Host edge\n User alice\nHost relay\n User work\n ProxyJump edge\n"));
        assert complex.entries.size() == 4;
        assert complex.entries.get("bob@localhost:6001#2").alias.equals("alternate");
        assert complex.entries.get("bob@localhost:6001").jump.equals("alice@edge:22,work@relay:22");
        assert complex.entries.get("bob@localhost:6001").misses == 4;
        assert new SshConfig("Host a\nUser u\nProxyJump b\nHost b\nUser v\nProxyJump a").entries.isEmpty();
        for (String unsafe : new String[]{"Include ../keys", "Include config", "Host test\nMatch exec false\nUser u"}) {
            try {
                new SshConfig(unsafe, java.util.Collections.singletonMap("config", unsafe));
                throw new AssertionError("Expected unsupported config");
            } catch (IllegalArgumentException expected) {}
        }
        System.out.println("SSH config checks passed");
    }
}
