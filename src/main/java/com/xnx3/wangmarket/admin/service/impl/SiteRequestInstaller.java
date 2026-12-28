package com.xnx3.wangmarket.admin.service.impl;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.logging.Level;
import java.util.logging.Logger;

import org.springframework.core.io.ClassPathResource;
import org.springframework.util.StreamUtils;

import com.jcraft.jsch.ChannelSftp;
import com.jcraft.jsch.JSchException;
import com.jcraft.jsch.Session;
import com.jcraft.jsch.SftpException;
import com.xnx3.wangmarket.admin.G;
import com.xnx3.wangmarket.system.PublishConfig;
import com.xnx3.wangmarket.system.PublishUtil;

/** 首次安装时检查公网机并部署访问服务。连接测试、下载失败都不会改变当前发布配置。 */
public final class SiteRequestInstaller {
	private static final Logger LOGGER = Logger.getLogger(SiteRequestInstaller.class.getName());
	// 新装与 7.4.0 升级共用 8.0 的访问程序，旧版安装向导仍可使用原来的下载地址。
	static final String DOWNLOAD = "https://down.zvo.cn/wangmarket/version/v8.0/site-request";

	private static final String CONFIG = "/mnt/wangmarket/config.properties";

	/** 网站服务的监听端口与 SSH、后台端口相互独立。每次启动及安装时读取实际配置。 */
	public static int websitePort() throws IOException, JSchException, InterruptedException {
		java.util.Properties config = new java.util.Properties();
		if (PublishUtil.getPublishType(null) == PublishUtil.TYPE_SEO) {
			String value = SeparatedSitePublisher.runRemoteCommand(
					"awk '/^[[:space:]]*server[.]port[[:space:]]*=/' " + CONFIG, "读取网站端口", null);
			config.load(new java.io.StringReader(value));
		} else {
			java.nio.file.Path path = java.nio.file.Paths.get(CONFIG);
			if (java.nio.file.Files.exists(path)) {
				try (java.io.Reader reader = java.nio.file.Files.newBufferedReader(path)) {
					config.load(reader);
				}
			}
		}
		int port = parseWebsitePort(config.getProperty("server.port", "80"));
		PublishUtil.setWebsitePort(port);
		return port;
	}

	static int parseWebsitePort(String value) throws IOException {
		String number = value.trim();
		int port = number.matches("[0-9]{1,5}") ? Integer.parseInt(number) : 0;
		if (port < 1 || port > 65535) {
			throw new IOException(CONFIG + " 中的 server.port 必须是 1 到 65535 的整数");
		}
		return port;
	}

	/** 安装页仅提交目标主机和端口，使用标准输入传输，远程脚本中的命令固定。 */
	public static void configureAdmin(String target) throws IOException, JSchException, InterruptedException {
		if (!target.isEmpty()) {
			validateAdminTarget(target);
		}
		String script = "set -eu\ncd /mnt/wangmarket\n"
				+ "tmp=$(mktemp .admin.XXXXXX)\ntrap 'rm -f -- \"$tmp\"' EXIT\n"
				+ "sed '/^[[:space:]]*server[.]admin[.]domain[[:space:]]*=/d' config.properties > \"$tmp\"\n"
				+ "printf '\\nserver.admin.domain=%s\\n' '" + target + "' >> \"$tmp\"\n"
				+ "chmod --reference=config.properties \"$tmp\"\nchown --reference=config.properties \"$tmp\"\n"
				+ "cp -p config.properties \"$tmp.old\"\nmv -f \"$tmp\" config.properties\n"
				+ "if ! ./start-site-request.sh; then mv -f \"$tmp.old\" config.properties; ./start-site-request.sh; exit 1; fi\n"
				+ "rm -f -- \"$tmp.old\"\n";
		SeparatedSitePublisher.runRemoteCommand("/bin/sh -s", "设置管理后台转发", script.getBytes(StandardCharsets.UTF_8));
	}

	static void validateAdminTarget(String target) throws IOException {
		if (!target.matches("[a-zA-Z0-9.-]+:[0-9]{1,5}")) {
			throw new IOException("请填写网站服务器可连接的后台地址和端口，例如 192.168.1.20:8085");
		}
		java.net.URI address = java.net.URI.create("http://" + target);
		if (address.getHost() == null || address.getPort() < 1 || address.getPort() > 65535) {
			throw new IOException("后台地址或端口无效");
		}
	}

	private SiteRequestInstaller() {
	}

	/** 测试与实际安装分别校验当前服务器，不能依赖浏览器上一次的测试结果。 */
	public static String prepare(PublishConfig config, boolean testOnly)
			throws IOException, JSchException, SftpException, InterruptedException {
		if (config.type != PublishUtil.TYPE_SEO || !config.host.matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}")
				|| config.username.isEmpty() || config.password.isEmpty()) {
			throw new IOException("请填写服务器 IPv4 地址、SSH 账号和密码");
		}
		for (String part : config.host.split("\\.")) {
			if (Integer.parseInt(part) > 255) {
				throw new IOException("请填写有效的服务器 IPv4 地址");
			}
		}

		Session session = SeparatedSitePublisher.newSession(config);
		try {
			session.connect(SeparatedSitePublisher.CONNECT_TIMEOUT);
			ChannelSftp sftp = (ChannelSftp) session.openChannel("sftp");
			try {
				sftp.connect(SeparatedSitePublisher.CONNECT_TIMEOUT);
				byte[] script = resource("install.sh");
				String status = SeparatedSitePublisher.run(session, "/bin/sh -s -- check", "检查公网服务器", script);
				if ("existing".equals(status)) {
					return "已有访问服务运行正常，可直接使用";
				}
				if (!"fresh".equals(status)) {
					throw new IOException("无法确认公网服务器的安装状态");
				}
				if (testOnly) {
					return "连接成功，服务器环境检查通过";
				}
				install(session, sftp, script);
				return "访问服务已安装并启动";
			} finally {
				sftp.disconnect();
			}
		} finally {
			session.disconnect();
		}
	}

	/** 使用后台生成的临时目录。远程命令只包含固定参数和随机目录名。 */
	private static void install(Session session, ChannelSftp sftp, byte[] script)
			throws IOException, SftpException, JSchException, InterruptedException {
		byte[] binary;
		try {
			binary = download();
		} catch (IOException e) {
			throw new IOException("从 down.zvo.cn 下载访问程序失败，请检查管理端网络及文件版本。" + e.getMessage(), e);
		}
		String dir = "/tmp/wangmarket-" + UUID.randomUUID();
		String target = dir + "/site-request";
		sftp.mkdir(dir);
		try {
			sftp.chmod(0700, dir);
			sftp.put(new ByteArrayInputStream(binary), target);
			sftp.put(new ByteArrayInputStream(resource("site-request.service")), target + ".service");
			String status = SeparatedSitePublisher.run(session, "/bin/sh -s -- install " + target + " separated",
					"安装公网访问服务", script);
			if (!"installed".equals(status) && !"existing".equals(status)) {
				throw new IOException("未收到访问服务启动成功的确认，请重新测试连接");
			}
		} finally {
			try {
				SeparatedSitePublisher.run(session, "rm -f -- " + target + " " + target + ".service && rmdir -- " + dir,
						"清理安装文件", null);
			} catch (IOException | JSchException e) {
				LOGGER.log(Level.WARNING, "无法清理本次安装的临时目录 " + dir, e);
			}
		}
	}

	// Windows 检出的资源可能使用 CRLF，交给 Linux 的 shell 和 systemd 前统一行尾。
	static byte[] resource(String name) throws IOException {
		try (InputStream input = new ClassPathResource("META-INF/site-request/" + name).getInputStream()) {
			return StreamUtils.copyToString(input, StandardCharsets.UTF_8).replace("\r\n", "\n").getBytes(StandardCharsets.UTF_8);
		}
	}

	private static byte[] download() throws IOException {
		HttpURLConnection connection = (HttpURLConnection) new URL(DOWNLOAD).openConnection();
		// 下载站会拒绝 Java 默认客户端标识，明确标注网市场安装程序及版本。
		connection.setRequestProperty("User-Agent", "Wangmarket-Installer/" + G.VERSION);
		connection.setConnectTimeout(15_000);
		connection.setReadTimeout(30_000);
		connection.setInstanceFollowRedirects(false);
		try {
			if (connection.getResponseCode() != HttpURLConnection.HTTP_OK) {
				throw new IOException("HTTP " + connection.getResponseCode());
			}
			try (InputStream input = connection.getInputStream()) {
				return StreamUtils.copyToByteArray(input);
			}
		} finally {
			connection.disconnect();
		}
	}
}
