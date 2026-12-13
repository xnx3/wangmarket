package com.xnx3.wangmarket.admin.service.impl;

import java.io.IOException;
import java.util.logging.Level;
import java.util.logging.Logger;

import org.springframework.web.util.HtmlUtils;

import com.jcraft.jsch.JSchException;
import com.xnx3.j2ee.vo.BaseVO;
import com.xnx3.wangmarket.admin.util.DomainUtil;

/** SEO 发布机的域名绑定和换绑，沿用原项目的站点目录与 Nginx 安装位置。 */
final class SeoDomainBinding {

	private static final Logger LOGGER = Logger.getLogger(SeoDomainBinding.class.getName());
	private static final String VHOSTS = "/mnt/nginx/conf/vhosts/";
	private static final String NGINX = "/mnt/nginx/sbin/nginx";

	private SeoDomainBinding() { }

	static BaseVO bind(Integer siteId, String oldDomain, String domain) {
		return bind(siteId, oldDomain, domain, SeparatedSitePublisher::runRemoteCommand);
	}

	static BaseVO bind(Integer siteId, String oldDomain, String domain, RemoteCommand remote) {
		String normalized = DomainUtil.normalizeBindDomain(domain);
		String previous = DomainUtil.normalizeBindDomain(oldDomain);
		if (normalized == null || normalized.isEmpty()) {
			return BaseVO.failure("请填写有效的绑定域名");
		}
		if (previous == null) {
			return BaseVO.failure("原绑定域名格式不正确，请管理员检查");
		}
		if (normalized.equals(previous)) {
			return BaseVO.success();
		}
		// 编号目录和域名目录使用同一个父目录，纯数字名称留给站点编号。
		if (normalized.matches("[0-9]+")) {
			return BaseVO.failure("SEO 站点的绑定域名不能只包含数字");
		}
		try {
			remote.run(configureCommand(siteId, previous, normalized), "配置 SEO 发布机域名 " + normalized);
			return BaseVO.success();
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return BaseVO.failure("配置 SEO 发布机域名已中断，请重新提交");
		} catch (IOException | JSchException e) {
			LOGGER.log(Level.WARNING, "配置 SEO 发布机域名失败：" + normalized, e);
			return BaseVO.failure("配置 SEO 发布机域名失败：" + HtmlUtils.htmlEscape(String.valueOf(e.getMessage())));
		}
	}

	private static String configureCommand(Integer siteId, String oldDomain, String domain) {
		String root = SeparatedSitePublisher.WEB_ROOT + domain;
		String config = VHOSTS + domain + ".conf";
		boolean rebind = !oldDomain.isEmpty();
		String source = rebind ? SeparatedSitePublisher.WEB_ROOT + oldDomain
				: siteId != null && siteId > 0 ? SeparatedSitePublisher.WEB_ROOT + siteId : "";
		String legacy = rebind || source.isEmpty() ? "" : SeparatedSitePublisher.LEGACY_DRAFT_ROOT + siteId;
		String oldConfig = rebind ? VHOSTS + oldDomain + ".conf" : "";
		// 域名已通过 DomainUtil 校验，可以安全地放入固定脚本与 Nginx 配置。
		// 同一把锁串行执行配置检测与重载，暂存文件不匹配 vhosts/*.conf。
		// 只允许重试内容相同的配置，保留发布机上手工维护的同名配置。
		String lockSource = source.isEmpty() ? "" : "flock -w 30 " + SeparatedSitePublisher.publishLock(source) + " ";
		return lockSource + "flock -w 30 " + SeparatedSitePublisher.publishLock(root) + " "
				+ "flock -w 30 " + VHOSTS + ".wangmarket-bind.lock /bin/sh -s <<'WANGMARKET_BIND'\n"
				+ "set -eu\n"
				+ "root=" + root + "\n"
				+ "config=" + config + "\n"
				+ "source=" + source + "\n"
				+ "legacy=" + legacy + "\n"
				+ "oldConfig=" + oldConfig + "\n"
				+ "if [ -L \"$root\" ] || [ -L \"$config\" ] || [ -L \"$oldConfig\" ]; then "
				+ "echo '站点目录或配置是符号链接' >&2; exit 1; fi\n"
				+ "if [ -z \"$oldConfig\" ] && [ ! -e \"$source\" ] && [ ! -L \"$source\" ]; then source=$legacy; fi\n"
				+ "if [ -L \"$source\" ] || { [ -e \"$source\" ] && [ ! -d \"$source\" ]; }; then "
				+ "echo '原站点目录不是普通目录' >&2; exit 1; fi\n"
				+ "if [ -d \"$source\" ] && [ -e \"$root\" ]; then "
				+ "echo '目标域名目录已存在，请管理员检查，原站点目录已保留' >&2; exit 1; fi\n"
				+ "tmp=$(mktemp \"${config}.tmp.XXXXXX\")\n"
				+ "created=0\n"
				+ "moved=0\n"
				+ "oldBackup=\n"
				+ "cleanup() {\n"
				+ "    status=$?\n"
				+ "    set +e\n"
				+ "    if [ \"$status\" -ne 0 ]; then\n"
				+ "        if [ \"$created\" -eq 1 ]; then rm -f -- \"$config\"; fi\n"
				+ "        if [ \"$moved\" -eq 1 ]; then\n"
				+ "            [ -z \"$mode\" ] || chmod \"$mode\" -- \"$root\"\n"
				+ "            if ! mv -nT -- \"$root\" \"$source\" || [ -e \"$root\" ]; then "
				+ "echo '原站点目录恢复失败，请管理员检查' >&2; fi\n"
				+ "        fi\n"
				+ "        if [ -n \"$oldBackup\" ] && [ ! -e \"$oldConfig\" ]; then\n"
				+ "            if ! mv -nT -- \"$oldBackup\" \"$oldConfig\" || [ -e \"$oldBackup\" ]; then "
				+ "echo \"原域名配置恢复失败，备份：$oldBackup\" >&2; fi\n"
				+ "        fi\n"
				+ "    elif [ -n \"$oldBackup\" ]; then\n"
				+ "        rm -f -- \"$oldBackup\"\n"
				+ "    fi\n"
				+ "    rm -f -- \"$tmp\"\n"
				+ "}\n"
				+ "trap cleanup EXIT\n"
				+ "trap 'exit 1' HUP INT TERM\n"
				+ "cat >\"$tmp\" <<'WANGMARKET_NGINX'\n"
				+ nginxConfig(domain)
				+ "WANGMARKET_NGINX\n"
				// 远端已成功但后台未收到响应时，允许对同一目标重试。
				+ "if [ -n \"$oldConfig\" ] && [ ! -d \"$source\" ]; then\n"
				+ "    if [ -e \"$oldConfig\" ] || [ ! -d \"$root\" ] || ! cmp -s \"$tmp\" \"$config\"; then "
				+ "echo '原站点目录不存在，请管理员检查' >&2; exit 1; fi\n"
				+ "fi\n"
				// 只退役由本程序写出的配置，防止连同手工配置的其他域名或规则一起移除。
				+ (rebind ? "if [ -e \"$oldConfig\" ]; then\n"
						+ "    if [ ! -f \"$oldConfig\" ] || ! cmp -s \"$oldConfig\" - <<'WANGMARKET_OLD_NGINX'\n"
						+ nginxConfig(oldDomain)
						+ "WANGMARKET_OLD_NGINX\n"
						+ "    then echo '原域名使用了自定义 Nginx 配置，请管理员检查' >&2; exit 1; fi\n"
						+ "    backup=$(mktemp \"${oldConfig}.tmp.XXXXXX\")\n"
						+ "    mv -fT -- \"$oldConfig\" \"$backup\"\n"
						+ "    oldBackup=$backup\n"
						+ "fi\n" : "")
				+ "if [ -e \"$config\" ]; then\n"
				+ "    if [ ! -f \"$config\" ] || ! cmp -s \"$tmp\" \"$config\"; then "
				+ "echo '发布机已有不同的同名 Nginx 配置，请管理员检查' >&2; exit 1; fi\n"
				+ "else\n"
				+ "    ln -T -- \"$tmp\" \"$config\"\n"
				+ "    created=1\n"
				+ "fi\n"
				+ "check=$(" + NGINX + " -t 2>&1) || { printf '%s\\n' \"$check\" >&2; exit 1; }\n"
				+ "if printf '%s\\n' \"$check\" | grep -Fq 'conflicting server name \"" + domain + "\"'; then "
				+ "printf '%s\\n' \"$check\" >&2; exit 1; fi\n"
				// 语法检查通过才移动页面。重载失败时把目录和权限恢复，便于原样重试。
				+ "if [ -d \"$source\" ]; then\n"
				+ "    mode=$(stat -c '%a' -- \"$source\")\n"
				+ "    if [ \"$(stat -c '%d' -- \"$source\")\" != \"$(stat -c '%d' -- "
				+ SeparatedSitePublisher.WEB_ROOT + ")\" ]; then echo '原目录和域名目录必须位于同一文件系统' >&2; exit 1; fi\n"
				+ "    mv -nT -- \"$source\" \"$root\"\n"
				+ "    if [ -e \"$source\" ]; then echo '域名目录已存在' >&2; exit 1; fi\n"
				+ "    moved=1\n"
				+ "    if [ -z \"$oldConfig\" ]; then chmod 755 -- \"$root\"; fi\n"
				+ "else\n"
				+ "    mkdir -p -- \"$root\"\n"
				+ "fi\n"
				+ NGINX + " -s reload\n"
				+ "WANGMARKET_BIND\n";
	}

	private static String nginxConfig(String domain) {
		return "server {\n"
				+ "    listen 80;\n"
				+ "    server_name " + domain + ";\n"
				+ "    root " + SeparatedSitePublisher.WEB_ROOT + domain + "/;\n"
				+ "    index index.html;\n"
				+ "}\n";
	}

	@FunctionalInterface
	interface RemoteCommand {
		void run(String command, String step) throws IOException, JSchException, InterruptedException;
	}
}
