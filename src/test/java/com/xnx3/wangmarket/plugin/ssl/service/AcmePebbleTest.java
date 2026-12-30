package com.xnx3.wangmarket.plugin.ssl.service;

import static org.junit.Assert.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;

import org.junit.Assume;
import org.junit.Test;

import com.xnx3.wangmarket.plugin.ssl.entity.SslCertificate;

/**
 * 仅在隔离的 Pebble 测试环境中运行。验证机构通过 5002 端口访问同一容器网络中的
 * site-request，测试站点编号 42 固定绑定 web.example.test。JVM 仅信任测试机构。
 */
public class AcmePebbleTest {
    @Test
    public void issueReloadAndRenew() throws Exception {
        Assume.assumeTrue("1".equals(System.getenv("WANGMARKET_TEST_PEBBLE")));
        String directory = "https://localhost:14000/dir";
        Website website = new Website();
        assertTrue(website.status().path("ready").asBoolean());
        Path root = Files.createTempDirectory("acme-test");
        SslCertificate item = new SslCertificate();
        item.domain = "web.example.test";
        item.siteid = 42;
        Acme.Issued first = new Acme(root, website, directory).issue(item);
        assertTrue(first.issued <= Instant.now().getEpochSecond());
        assertTrue(first.issued < first.renew && first.renew < first.expires);
        website.install(item, first.key, first.chain, first.expires);

        // 使用新客户端读取原有账号再签一次，模拟 Java 重启后的续期。
        Acme restarted = new Acme(root, website, directory);
        assertEquals(first.expires, restarted.existing(item.domain).expires);
        Acme.Issued second = restarted.issue(item);
        assertFalse(first.chain.equals(second.chain));
        website.install(item, second.key, second.chain, second.expires);
        restarted.delete(item.domain);
        assertNull(restarted.existing(item.domain));
    }
}
