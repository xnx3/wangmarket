package com.xnx3.wangmarket.system;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Properties;

import org.springframework.core.io.ClassPathResource;

import com.xnx3.j2ee.util.ApplicationPropertiesUtil;

/** 一次安装的发布配置。模式和 SSH 参数一起生效，避免发布线程读到两台服务器的混合配置。 */
public final class PublishConfig {
	static final String MODE = "wangmarket.deployment.mode";
	private static final String HOST = "cloud.server.sftp.host";
	private static final String PORT = "cloud.server.sftp.port";
	private static final String USER = "cloud.server.sftp.username";
	private static final String PASSWORD = "cloud.server.sftp.password";

	public final int type;
	public final String host;
	private final String port;
	public final String username;
	public final String password;

	public PublishConfig(String mode, String host, String username, String password) {
		this(mode, host, null, username, password);
	}

	public PublishConfig(String mode, String host, String port, String username, String password) {
		this.type = PublishUtil.parseDefaultPublishType(mode);
		this.host = host == null ? "" : host.trim();
		// 旧配置和旧版安装向导没有端口字段，沿用 SSH 默认端口。
		this.port = port == null ? "22" : port.trim();
		this.username = username == null ? "" : username.trim();
		// 密码允许包含首尾空格、反斜线等字符。
		this.password = password == null ? "" : password;
	}

	static PublishConfig load() {
		return new PublishConfig(ApplicationPropertiesUtil.getProperty(MODE),
				ApplicationPropertiesUtil.getProperty(HOST), ApplicationPropertiesUtil.getProperty(PORT),
				ApplicationPropertiesUtil.getProperty(USER), ApplicationPropertiesUtil.getProperty(PASSWORD));
	}

	/** 连接和保存时校验端口，手工配置有误时仍能启动后台并提示具体原因。 */
	public int getPort() throws IOException {
		int number = port.matches("[0-9]{1,5}") ? Integer.parseInt(port) : 0;
		if (number < 1 || number > 65535) {
			throw new IOException("SSH 登录端口号必须是 1 到 65535 之间的整数");
		}
		return number;
	}

	/** 使用启动时实际加载的配置。Windows 便携包通过 Tomcat 映射到 data/application.properties。 */
	public void save() throws IOException {
		save(new ClassPathResource("application.properties").getFile().toPath());
	}

	void save(Path file) throws IOException {
		Properties settings = new Properties();
		settings.setProperty(MODE, type == PublishUtil.TYPE_SEO ? "separated" : "combined");
		if (type == PublishUtil.TYPE_SEO) {
			settings.setProperty(HOST, host);
			settings.setProperty(PORT, Integer.toString(getPort()));
			settings.setProperty(USER, username);
			settings.setProperty(PASSWORD, password);
		}

		// 按字节保留原文件的中文注释及其他配置，只替换本次管理的键。
		String original = new String(Files.readAllBytes(file), StandardCharsets.ISO_8859_1);
		String newline = original.contains("\r\n") ? "\r\n" : "\n";
		original = withoutPublishSettings(original);
		// Properties.store 负责对密码中的特殊字符及非 ASCII 文本转义，去掉自动生成的日期行。
		ByteArrayOutputStream bytes = new ByteArrayOutputStream();
		settings.store(bytes, null);
		String block = bytes.toString("ISO-8859-1");
		block = block.substring(block.indexOf('\n') + 1).replace(System.lineSeparator(), newline);
		if (!original.isEmpty() && !original.endsWith("\n")) {
			original += newline;
		}

		Path temp = Files.createTempFile(file.getParent(), ".publish-", ".tmp");
		try {
			Files.write(temp, (original + block).getBytes(StandardCharsets.ISO_8859_1));
			Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
			PublishUtil.activate(this);
		} finally {
			Files.deleteIfExists(temp);
		}
	}

	/** 按 Properties 的逻辑行处理重复键和反斜线续行，避免遗留旧密码或误删其他配置。 */
	private static String withoutPublishSettings(String original) throws IOException {
		StringBuilder kept = new StringBuilder();
		String[] lines = original.split("(?<=\\n)");
		for (int i = 0; i < lines.length; i++) {
			String line = lines[i];
			String trimmed = line.trim();
			if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.startsWith("!")) {
				kept.append(line);
				continue;
			}
			while (i + 1 < lines.length && continued(lines[i])) {
				line += lines[++i];
			}
			Properties entry = new Properties();
			entry.load(new StringReader(line));
			if (!entry.containsKey(MODE) && !entry.containsKey(HOST) && !entry.containsKey(PORT)
					&& !entry.containsKey(USER) && !entry.containsKey(PASSWORD)) {
				kept.append(line);
			}
		}
		return kept.toString();
	}

	// 换行前的反斜线为奇数个时，下一行仍是当前属性值的一部分。
	private static boolean continued(String line) {
		int end = line.length() - (line.endsWith("\r\n") ? 2 : 1);
		int start = end;
		while (start > 0 && line.charAt(start - 1) == '\\') {
			start--;
		}
		return (end - start) % 2 == 1;
	}
}
