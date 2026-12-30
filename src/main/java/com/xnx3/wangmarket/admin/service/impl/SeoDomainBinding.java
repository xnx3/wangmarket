package com.xnx3.wangmarket.admin.service.impl;

import java.io.IOException;
import java.io.OutputStream;
import java.net.URI;
import java.util.concurrent.TimeUnit;
import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;

import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.web.util.HtmlUtils;

import com.jcraft.jsch.JSchException;
import com.xnx3.j2ee.service.SqlService;
import com.xnx3.j2ee.vo.BaseVO;
import com.xnx3.j2ee.util.AttachmentUtil;
import com.xnx3.j2ee.util.SystemUtil;
import org.springframework.util.StreamUtils;
import com.xnx3.wangmarket.admin.entity.Site;
import com.xnx3.wangmarket.admin.util.DomainUtil;
import com.xnx3.wangmarket.system.PublishUtil;

import net.sf.json.JSONArray;
import net.sf.json.JSONObject;

/** 站点与系统入口统一从数据库同步。同机和分离部署共用管理命令及标准输入格式。 */
@Service
public class SeoDomainBinding {

	private static final Logger LOGGER = Logger.getLogger(SeoDomainBinding.class.getName());
	private static final String EXECUTABLE = "/mnt/wangmarket/site-request site ";
	private static final String ALIAS_TABLE = "plugin_more_domain";

	private final SqlService sqlService;
	private final JdbcTemplate jdbcTemplate;

	/** 由资源统计插件提供。全量同步传 null，一次查询全部欠费编号，单站更新只查对应账号。 */
	@FunctionalInterface
	public interface Arrears {
		Set<Integer> findOverdrawn(Integer siteId);
	}

	@Autowired(required = false)
	Arrears arrears;

	/** 独立 SSL管理插件提供开关。卸载插件后即使保留原配置，也应释放公网 HTTPS 端口。 */
	@FunctionalInterface
	public interface Https {
		boolean enabled();
	}

	@Autowired(required = false)
	Https https;

	@Autowired
	private ApplicationEventPublisher events;

	/** 插件在事务提交后按编号重新读取绑定。空编号表示系统入口或整批域名已变化。 */
	public static final class DomainsChanged {
		public final Integer siteId;

		DomainsChanged(Integer siteId) {
			this.siteId = siteId;
		}
	}

	private BaseVO notifyDomains(BaseVO result, Integer siteId) {
		if (result.getResult() == BaseVO.SUCCESS && events != null) {
			events.publishEvent(new DomainsChanged(siteId));
		}
		return result;
	}

	// 只保留上次全量同步中每个站点被跳过的域名。预览和日常状态同步共用同一份结果。
	private volatile Map<Integer, Set<String>> skippedDomains = Collections.emptyMap();

	public SeoDomainBinding(SqlService sqlService, JdbcTemplate jdbcTemplate) {
		this.sqlService = sqlService;
		this.jdbcTemplate = jdbcTemplate;
	}

	/** 只允许固定的管理子命令，所有来自用户的数据都经标准输入传递。 */
	private static String execute(String command, String step, byte[] input)
			throws IOException, JSchException, InterruptedException {
		if (PublishUtil.getPublishType(null) == PublishUtil.TYPE_SEO) {
			return SeparatedSitePublisher.runRemoteCommand(command, step, input);
		}
		Process process = new ProcessBuilder(command.split(" ")).redirectErrorStream(true).start();
		try {
			try (OutputStream stdin = process.getOutputStream()) {
				stdin.write(input);
			}
			// 本地管理命令只输出成功标记或错误原因。超时时终止子进程，避免一直占用请求线程。
			if (!process.waitFor(120, TimeUnit.SECONDS)) {
				throw new IOException(step + "超时");
			}
			if (process.exitValue() != 0) {
				throw new IOException(step + "失败：" + StreamUtils.copyToString(process.getInputStream(), StandardCharsets.UTF_8));
			}
			return StreamUtils.copyToString(process.getInputStream(), StandardCharsets.UTF_8).trim();
		} finally {
			process.getInputStream().close();
			process.destroyForcibly();
		}
	}

	/** 对插件只开放固定入口，验证响应、证书和私钥均走标准输入，不出现在命令行中。 */
	public static String ssl(byte[] input) throws IOException, JSchException, InterruptedException {
		return execute("/mnt/wangmarket/site-request ssl", "同步 HTTPS", input);
	}

	/** 普通同步不发送整站标记，只有页面全部发布成功才通知 Rust 关闭该站回源。 */
	public BaseVO sync(int siteId) {
		return sync(siteId, false);
	}

	public BaseVO sync(int siteId, boolean published) {
		if (siteId <= 0) {
			return BaseVO.failure("站点编号无效");
		}
		synchronized (SeparatedSitePublisher.siteLock(siteId)) {
			Site site = sqlService.findById(Site.class, siteId);
			return site == null ? BaseVO.failure("站点不存在") : sync(site, site.getBindDomain(), published);
		}
	}

	public synchronized BaseVO sync(Site site, String domain, boolean published) {
		try {
			JSONObject record = siteRecord(site, domain, SystemUtil.get("AUTO_ASSIGN_DOMAIN"), aliases(site.getId()));
			if (published) {
				record.put("full_site_published", true);
			}
			return notifyDomains(send("sync", record.toString(), "同步站点 " + site.getId(), SeoDomainBinding::execute), site.getId());
		} catch (RuntimeException e) {
			LOGGER.log(Level.WARNING, "读取站点配置失败，站点 " + site.getId(), e);
			return BaseVO.failure("读取站点配置失败，请查看后台日志");
		}
	}

	public BaseVO delete(int siteId) {
		synchronized (SeparatedSitePublisher.siteLock(siteId)) {
			JSONObject payload = new JSONObject();
			payload.put("id", siteId);
			return notifyDomains(send("delete", payload.toString(), "撤销站点 " + siteId, SeoDomainBinding::execute), siteId);
		}
	}

	/** IP 由代理直接识别。仅独立的附件域名参与入站分流。 */
	static String host(String address) {
		if (address == null || address.trim().isEmpty()) {
			return "";
		}
		String url = address.trim();
		String host = URI.create(url.startsWith("//") || url.contains("://") ? url : "http://" + url).getHost();
		if (host == null || host.contains(":") || host.matches("[0-9.]+")) {
			return "";
		}
		return host.toLowerCase(java.util.Locale.ROOT).replaceFirst("\\.$", "");
	}

	JSONObject systemRecord(String master, String storage, boolean local, boolean keepCopy) {
		JSONObject data = new JSONObject();
		// 访问端整体替换系统快照，省略开关即恢复默认关闭。
		if (https != null && https.enabled()) {
			data.put("https", true);
		}
		String admin = host(master);
		if (!admin.isEmpty()) {
			data.put("admin", admin);
		}
		if (local || keepCopy) {
			// 副本模式只发送入站域名，旧页面的独立回源地址由网站访问服务器读取。
			if (!local) {
				data.put("keep_local_copy", true);
			}
			String attachments = host(storage);
			if (!attachments.isEmpty() && !attachments.equals(admin)) {
				data.put("attachments", attachments);
			}
		} else if (storage != null && !storage.trim().isEmpty()) {
			data.put("origin", storage.trim());
		}
		return data;
	}

	/** 初次启动尚未选择存储方式，FileUpload 的默认相对路径无法作为云端地址。 */
	static String storageAddress(String mode) {
		if (mode == null || mode.trim().isEmpty()) {
			return null;
		}
		return AttachmentUtil.MODE_LOCAL_FILE.equalsIgnoreCase(mode)
				? SystemUtil.get("ATTACHMENT_FILE_URL") : AttachmentUtil.netUrl();
	}

	public BaseVO syncSystem() {
		String mode = SystemUtil.get("ATTACHMENT_FILE_MODE");
		boolean local = AttachmentUtil.MODE_LOCAL_FILE.equalsIgnoreCase(mode);
		// 未初始化的文件组件也会给出默认本地对象，只有明确选择本地存储才修改它。
		if (local && AttachmentUtil.getStorageMode() instanceof cn.zvo.fileupload.storage.local.LocalStorage) {
			((cn.zvo.fileupload.storage.local.LocalStorage) AttachmentUtil.getStorageMode()).setLocalFilePath("/mnt/wangmarket/");
		}
		String url = storageAddress(mode);
		boolean keepCopy = !local && url != null && PublishUtil.keepLocalCopy();
		if (keepCopy) {
			AttachmentFileUpload.install();
		}
		JSONObject data = systemRecord(SystemUtil.get("MASTER_SITE_URL"), url, local, keepCopy);
		return notifyDomains(send("system", data.toString(), "同步后台和附件入口", SeoDomainBinding::execute), null);
	}

	public String exportSites() {
		return "[" + String.join(",", records(readSites(), allAliases(),
				SystemUtil.get("AUTO_ASSIGN_DOMAIN"), new HashMap<>())) + "]";
	}

	/**
	 * 全量同步和导出只读取路由所需的五列。旧站点的域名、容量等字段可能为空，
	 * 直接加载受 Hibernate 管理的实体会把 getter 补出的默认值写回旧记录。
	 * 这里构造的对象只用于生成同步数据，不加入持久化会话。
	 */
	public List<Site> readSites() {
		return readSites(null);
	}

	/** 证书任务可在签发前按编号复核归属，不逐站加载关联实体。 */
	public List<Site> readSites(Integer siteId) {
		String query = "SELECT id, domain, bind_domain, state, expiretime FROM site";
		return jdbcTemplate.query(siteId == null ? query : query + " WHERE id = ?", (row, index) -> {
			Site site = new Site();
			site.setId(row.getInt("id"));
			site.setDomain(row.getString("domain"));
			site.setBindDomain(row.getString("bind_domain"));
			site.setState(row.getShort("state"));
			site.setExpiretime(row.getInt("expiretime"));
			return site;
		}, siteId == null ? new Object[0] : new Object[] {siteId});
	}

	/** 启动时批量读取可选插件的附加域名，避免逐站查询。 */
	public Map<Integer, List<String>> allAliases() {
		Map<Integer, List<String>> allAliases = new HashMap<>();
		if (hasAliasTable()) {
			jdbcTemplate.query("SELECT siteid, domain FROM " + ALIAS_TABLE, row -> {
				allAliases.computeIfAbsent(row.getInt("siteid"), key -> new ArrayList<>()).add(row.getString("domain"));
			});
		}
		return allAliases;
	}

	/** 先按编号分配规范化后的域名再分批。保留数据库原值，空域名站点仍需同步冻结和到期状态。 */
	private List<String> records(List<Site> sites, Map<Integer, List<String>> aliases, String assigned,
			Map<Integer, Set<String>> skipped) {
		// 查询失败时向上传递异常，禁止把一次读库故障当成所有账号都已结清。
		Set<Integer> overdrawn = arrears == null ? Collections.emptySet() : arrears.findOverdrawn(null);
		List<Site> ordered = new ArrayList<>(sites);
		ordered.sort(Comparator.comparingInt(Site::getId));
		Map<String, Integer> owners = new HashMap<>();
		List<String> output = new ArrayList<>();
		for (Site site : ordered) {
			int id = site.getId();
			Set<String> names = DomainUtil.domains(site.getBindDomain(), site.getDomain(), assigned,
					aliases.getOrDefault(id, Collections.emptyList()));
			names.removeIf(name -> {
				Integer owner = owners.putIfAbsent(name, id);
				if (owner == null) {
					return false;
				}
				skipped.computeIfAbsent(id, key -> new HashSet<>()).add(name);
				LOGGER.warning("域名 " + name + " 重复，保留站点 " + owner + "，跳过站点 " + id + " 的该域名");
				return true;
			});
			output.add(siteRecord(site, names, overdrawn).toString());
		}
		return output;
	}

	public synchronized BaseVO syncAll() {
		return notifyDomains(syncAll(readSites(), allAliases(), SystemUtil.get("AUTO_ASSIGN_DOMAIN"), SeoDomainBinding::execute), null);
	}

	/** 扣费或充值提交后读取最新余额。多个站点一起导入，避免每个站点都建立 SSH 连接、重写站点表。 */
	public synchronized BaseVO syncBalances(Set<Integer> changed) {
		if (changed.isEmpty() || arrears == null) {
			return BaseVO.success();
		}
		Set<Integer> overdrawn = arrears.findOverdrawn(changed.size() == 1 ? changed.iterator().next() : null);
		// 只发 [编号, 状态]。每条最多 19 字节，十万条也在现有 8 MiB 管理命令限制之内。
		java.util.StringJoiner rows = new java.util.StringJoiner(",", "[", "]");
		for (Integer id : changed) {
			rows.add("[" + id + "," + overdrawn.contains(id) + "]");
		}
		BaseVO result = send("arrears", rows.toString(), "同步网站欠费状态", SeoDomainBinding::execute);
		return notifyDomains(result, changed.size() == 1 ? changed.iterator().next() : null);
	}

	BaseVO syncAll(List<Site> sites, Map<Integer, List<String>> aliases, String assigned, RemoteCommand remote) {
		Map<Integer, Set<String>> skipped = new HashMap<>();
		List<String> batch = records(sites, aliases, assigned, skipped);
		BaseVO result = importSites(batch, 8 * 1024 * 1024, remote);
		// 只有所有批次成功才切换。原站解绑后，下次全量同步重新计算归属。
		if (result.getResult() == BaseVO.SUCCESS) {
			skippedDomains = skipped;
		}
		return result;
	}

	/** 主域名、自动域名和插件域名共用同一过滤规则，单站刷新不能抢占历史重名。 */
	public void removeSkippedDomains(int siteId, Set<String> names) {
		Set<String> skipped = skippedDomains.get(siteId);
		if (skipped != null) {
			names.removeAll(skipped);
		}
	}

	/** 以 Rust 序列化到控制套接字的实际字节数分批，计入外层命令和 serde 补全的缺省字段。 */
	static BaseVO importSites(List<String> records, int limit, RemoteCommand remote) {
		final int envelope = "{\"operation\":\"import\",\"sites\":[]}".getBytes(StandardCharsets.UTF_8).length;
		// 未安装计费插件时省略 arrears，Rust 在写入控制套接字前会补默认值。
		final int defaults = ",\"full_site_published\":false,\"arrears\":false".getBytes(StandardCharsets.UTF_8).length;
		StringBuilder batch = new StringBuilder();
		int used = envelope;
		for (String record : records) {
			int bytes = record.getBytes(StandardCharsets.UTF_8).length + defaults;
			if (bytes + envelope > limit) {
				return BaseVO.failure("单个站点的域名记录超过管理命令容量");
			}
			if (batch.length() > 0 && used + 1 + bytes > limit) {
				BaseVO result = send("import", "[" + batch + "]", "批量同步站点", remote);
				if (result.getResult() != BaseVO.SUCCESS) {
					return result;
				}
				batch.setLength(0);
				used = envelope;
			}
			if (batch.length() > 0) {
				batch.append(',');
				used++;
			}
			batch.append(record);
			used += bytes;
		}
		return batch.length() == 0 ? BaseVO.success() : send("import", "[" + batch + "]", "批量同步站点", remote);
	}

	BaseVO validateAdditionalDomain(String domain, int siteId) {
		if (hasAliasTable() && !jdbcTemplate.queryForList("SELECT siteid FROM " + ALIAS_TABLE
				+ " WHERE LOWER(TRIM(domain)) IN (?, ?) AND siteid <> ?", Integer.class, domain, domain + ".", siteId).isEmpty()) {
			return BaseVO.failure("此域名已经被其他站点作为附加域名绑定");
		}
		return BaseVO.success();
	}

	public List<String> aliases(int siteId) {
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

	JSONObject siteRecord(Site site, String domain, String assigned, List<String> aliases) {
		Set<String> names = DomainUtil.domains(domain, site.getDomain(), assigned, aliases);
		removeSkippedDomains(site.getId(), names);
		return siteRecord(site, names, arrears == null ? Collections.emptySet() : arrears.findOverdrawn(site.getId()));
	}

	private JSONObject siteRecord(Site site, Set<String> names, Set<Integer> overdrawn) {
		JSONObject payload = new JSONObject();
		payload.put("id", site.getId());
		payload.put("domains", JSONArray.fromObject(names));
		payload.put("frozen", Site.STATE_FREEZE.equals(site.getState()));
		if (arrears != null) {
			payload.put("arrears", overdrawn.contains(site.getId()));
		}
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
