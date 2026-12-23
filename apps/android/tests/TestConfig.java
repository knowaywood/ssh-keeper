package io.sshkeeper.mobile;

import java.util.Arrays;

public class TestConfig {
    public static void main(String[] args) {
        SshConfig c = new SshConfig("Host dev other\nHostName BOX\nUser Alice\nPort=2222\n"
            + "Host lab\nHostName box\nUser bob\nPort 2222\nServerAliveInterval 0\nServerAliveCountMax 4\n"
            + "Host *\nUser ignore\nHost proxy\nUser root\nProxyJump relay\nHost bad\nUser a\nPort 99999");
        assert c.entries.size() == 2 && c.skipped == 4;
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
        System.out.println("SSH config checks passed");
    }
}
