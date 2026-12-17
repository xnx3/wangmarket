package com.xnx3.wangmarket.system;

import static org.junit.Assert.*;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class PublishConfigTest {
	@Rule public TemporaryFolder folder = new TemporaryFolder();
	private final PublishConfig original = PublishUtil.getConfig();

	@After
	public void restore() {
		PublishUtil.activate(original);
	}

	@Test
	public void savesOnceAndSwitchesModeAndSshParametersTogether() throws IOException {
		Path file = folder.newFile("application.properties").toPath();
		String keep = "# 本地设置\r\nother=keep\\\r\ncloud.server.sftp.host=value\r\npath=C:\\\\\r\n";
		Files.write(file, (keep + "  cloud.server.sftp.password:old\\\r\nsecret\r\n"
				+ "wangmarket.deployment.mode=combined\r\ncloud.server.sftp.password=old2").getBytes(StandardCharsets.UTF_8));
		String password = " #密=码:\\!  ";
		PublishConfig config = new PublishConfig("separated", " 192.0.2.1 ", " user ", password);
		config.save(file);
		assertEquals(PublishUtil.TYPE_SEO, PublishUtil.getPublishType(null));
		assertSame(config, PublishUtil.getConfig());
		byte[] saved = Files.readAllBytes(file);
		String text = new String(saved, StandardCharsets.UTF_8);
		assertTrue(text.startsWith(keep));
		assertFalse(text.contains("old"));
		assertFalse(text.contains("secret"));
		Properties reloaded = new Properties();
		try (InputStream input = Files.newInputStream(file)) {
			reloaded.load(input);
		}
		assertEquals("separated", reloaded.getProperty(PublishConfig.MODE));
		assertEquals("192.0.2.1", reloaded.getProperty("cloud.server.sftp.host"));
		assertEquals("user", reloaded.getProperty("cloud.server.sftp.username"));
		assertEquals(password, reloaded.getProperty("cloud.server.sftp.password"));
		config.save(file);
		assertArrayEquals(saved, Files.readAllBytes(file));

		new PublishConfig("combined", null, null, null).save(file);
		assertEquals(PublishUtil.TYPE_WANGMARKET, PublishUtil.getPublishType(null));
		assertEquals(keep + "wangmarket.deployment.mode=combined\r\n",
				new String(Files.readAllBytes(file), StandardCharsets.UTF_8));
	}

	@Test
	public void failedSaveKeepsThePreviousSettings() {
		PublishConfig next = new PublishConfig("separated", "192.0.2.1", "admin", "example");
		assertThrows(IOException.class, () -> next.save(folder.getRoot().toPath()));
		assertSame(original, PublishUtil.getConfig());
	}
}
