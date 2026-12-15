package com.xnx3.wangmarket.admin.service.impl;

import java.io.IOException;
import java.net.IDN;
import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;

import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.util.HtmlUtils;

import com.jcraft.jsch.JSchException;
import com.xnx3.j2ee.service.SqlService;
import com.xnx3.j2ee.vo.BaseVO;
import com.xnx3.wangmarket.admin.entity.Site;
import com.xnx3.wangmarket.admin.util.DomainUtil;
import com.xnx3.wangmarket.system.PublishUtil;

import net.sf.json.JSONArray;
import net.sf.json.JSONObject;

/** SEO 公网访问记录。后台数据库提供域名和有效期，发布机负责目录改名及原子更新。 */
@Service
public class SeoDomainBinding {

	private static final Logger LOGGER = Logger.getLogger(SeoDomainBinding.class.getName());
	private static final String EXECUTABLE = "/mnt/wangmarket/site-request site ";
	private static final String ALIAS_TABLE = "plugin_more_domain";

	private final SqlService sqlService;
	private final JdbcTemplate jdbcTemplate;

	public SeoDomainBinding(SqlService sqlService, JdbcTemplate jdbcTemplate) {
		this.sqlService = sqlService;
		this.jdbcTemplate = jdbcTemplate;
	}

	/** 首次绑定和换绑都由 Rust 同时处理目录与访问记录，成功后后台再保存新主域名。 */
	BaseVO bind(Site site, String oldDomain, String domain) {
		try {
			BaseVO validation = validateAdditionalDomain(domain, site.getId());
			if (validation.getResult() != BaseVO.SUCCESS) {
				return validation;
			}
			JSONObject record = siteRecord(site, domain, aliases(site.getId()));
			return bind(record, oldDomain, SeparatedSitePublisher::runRemoteCommand);
		} catch (RuntimeException e) {
			LOGGER.log(Level.WARNING, "读取 SEO 域名绑定信息失败，站点 " + site.getId(), e);
			return BaseVO.failure("读取 SEO 域名绑定信息失败，请查看后台日志");
		}
	}

	static BaseVO bind(JSONObject record, String oldDomain, RemoteCommand remote) {
		String domain = record.getString("domain");
		String previous = DomainUtil.normalizeBindDomain(oldDomain);
		if (record.getInt("id") <= 0 || domain.isEmpty() || domain.matches("[0-9]+") || previous == null) {
			return BaseVO.failure("请先保存站点，并填写有效的非纯数字绑定域名");
		}
		JSONObject payload = new JSONObject();
		payload.put("site", record);
		payload.put("previous", previous.isEmpty() ? null : previous);
		return send("bind", payload.toString(), "配置 SEO 发布机域名 " + domain, remote);
	}

	/** 只有用户确认的主域名仍属于当前站点时才解绑。附加域名配置留在后台，重绑时随站点一起恢复。 */
	static BaseVO unbind(int siteId, String oldDomain, String confirmedDomain, RemoteCommand remote) {
		String domain = DomainUtil.normalizeBindDomain(oldDomain);
		if (siteId <= 0 || domain == null || domain.isEmpty() || !domain.equals(DomainUtil.normalizeBindDomain(confirmedDomain))) {
			return BaseVO.failure("请在绑定域名窗口核对当前主域名并确认解绑");
		}
		JSONObject payload = new JSONObject();
		payload.put("id", siteId);
		payload.put("domain", domain);
		return send("unbind", payload.toString(), "解除 SEO 发布机域名 " + domain, remote);
	}

	/** 从数据库重读完整记录。冻结、续期和域名变更共用站点锁，避免较早通知覆盖新状态。 */
	public BaseVO sync(int siteId) {
		if (siteId <= 0 || PublishUtil.getPublishType(null) != PublishUtil.TYPE_SEO) {
			return BaseVO.success();
		}
		synchronized (SeparatedSitePublisher.siteLock(siteId)) {
			try {
				Site site = sqlService.findById(Site.class, siteId);
				if (site == null || PublishUtil.getPublishType(site) != PublishUtil.TYPE_SEO) {
					return BaseVO.success();
				}
				String domain = DomainUtil.normalizeBindDomain(site.getBindDomain());
				if (domain == null || domain.isEmpty()) {
					return BaseVO.success();
				}
				JSONObject record = siteRecord(site, domain, aliases(siteId));
				return send("sync", record.toString(), "同步 SEO 站点 " + siteId, SeparatedSitePublisher::runRemoteCommand);
			} catch (RuntimeException e) {
				LOGGER.log(Level.WARNING, "读取 SEO 公网状态失败，站点 " + siteId, e);
				return BaseVO.failure("读取 SEO 公网状态失败，请查看后台日志");
			}
		}
	}

	/** 用于导入已有站点。先从后台取完整状态，再在新访问服务启用公网端口前导入。 */
	public String exportSites() {
		if (PublishUtil.getPublishType(null) != PublishUtil.TYPE_SEO) {
			return "[]";
		}
		Map<Integer, List<String>> allAliases = new HashMap<>();
		if (hasAliasTable()) {
			jdbcTemplate.query("SELECT siteid, domain FROM " + ALIAS_TABLE, row -> {
				allAliases.computeIfAbsent(row.getInt("siteid"), key -> new ArrayList<>()).add(row.getString("domain"));
			});
		}
		JSONArray output = new JSONArray();
		for (Site site : sqlService.findAll(Site.class)) {
			String domain = DomainUtil.normalizeBindDomain(site.getBindDomain());
			if (PublishUtil.getPublishType(site) == PublishUtil.TYPE_SEO && domain != null && !domain.isEmpty()) {
				output.add(siteRecord(site, domain, allAliases.getOrDefault(site.getId(), Collections.emptyList())));
			}
		}
		return output.toString();
	}

	BaseVO validateAdditionalDomain(String domain, int siteId) {
		if (hasAliasTable() && !jdbcTemplate.queryForList("SELECT siteid FROM " + ALIAS_TABLE
				+ " WHERE LOWER(TRIM(domain)) IN (?, ?) AND siteid <> ?", Integer.class, domain, domain + ".", siteId).isEmpty()) {
			return BaseVO.failure("此域名已经被其他站点作为附加域名绑定");
		}
		return BaseVO.success();
	}

	private List<String> aliases(int siteId) {
		return hasAliasTable() ? jdbcTemplate.queryForList("SELECT domain FROM " + ALIAS_TABLE + " WHERE siteid = ?",
				String.class, siteId) : Collections.emptyList();
	}

	private boolean hasAliasTable() {
		// 多域名插件是可选的。使用 JDBC 元数据兼容后台已有的 SQLite 和 MySQL。
		return Boolean.TRUE.equals(jdbcTemplate.execute((ConnectionCallback<Boolean>) connection -> {
			try (ResultSet tables = connection.getMetaData().getTables(connection.getCatalog(), null,
					ALIAS_TABLE, new String[] {"TABLE"})) {
				while (tables.next()) {
					if (ALIAS_TABLE.equalsIgnoreCase(tables.getString("TABLE_NAME"))) {
						return true;
					}
				}
				return false;
			}
		}));
	}

	static JSONObject siteRecord(Site site, String domain, List<String> aliases) {
		Set<String> normalized = new LinkedHashSet<>();
		for (String value : aliases) {
			String alias = IDN.toASCII(value.trim(), IDN.USE_STD3_ASCII_RULES).toLowerCase(Locale.ROOT);
			if (alias.endsWith(".")) {
				alias = alias.substring(0, alias.length() - 1);
			}
			if (!alias.equals(domain)) {
				normalized.add(alias);
			}
		}
		JSONObject payload = new JSONObject();
		payload.put("id", site.getId());
		payload.put("domain", domain);
		payload.put("aliases", JSONArray.fromObject(normalized));
		payload.put("frozen", Site.STATE_FREEZE.equals(site.getState()));
		payload.put("expires_at", site.getExpiretime() == null ? 0 : Math.max(0, site.getExpiretime()));
		return payload;
	}

	private static BaseVO send(String operation, String payload, String step, RemoteCommand remote) {
		try {
			// 命令文本固定。JSON 从 SSH 标准输入发送，域名和站点数据无需参与 shell 拼接。
			remote.run(EXECUTABLE + operation, step, payload.getBytes(StandardCharsets.UTF_8));
			return BaseVO.success();
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return BaseVO.failure(step + "已中断，请重试同步");
		} catch (IOException | JSchException e) {
			LOGGER.log(Level.WARNING, step + "失败", e);
			return BaseVO.failure(HtmlUtils.htmlEscape(String.valueOf(e.getMessage())));
		}
	}

	@FunctionalInterface
	interface RemoteCommand {
		void run(String command, String step, byte[] input) throws IOException, JSchException, InterruptedException;
	}
}
