package com.xnx3.wangmarket.admin.util;

import java.net.IDN;
import java.util.Locale;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.Set;

import com.xnx3.j2ee.util.SystemUtil;
import com.xnx3.j2ee.util.SpringUtil;
import com.xnx3.wangmarket.admin.service.impl.SeoDomainBinding;
import com.xnx3.wangmarket.admin.entity.Site;

/**
 * 域名相关
 * @author 管雷鸣
 *
 */
public class DomainUtil {
	/**
	 * 规范化用户绑定的主机名。返回 null 表示格式无效，空字符串表示解除绑定。
	 */
	public static String normalizeBindDomain(String bindDomain){
		if(bindDomain == null){
			return "";
		}
		String domain = bindDomain.trim();
		if(domain.length() == 0){
			return "";
		}
		try{
			domain = IDN.toASCII(domain, IDN.USE_STD3_ASCII_RULES).toLowerCase(Locale.ROOT);
		}catch(IllegalArgumentException e){
			return null;
		}
		if(domain.length() > 30 || domain.startsWith(".") || domain.endsWith(".")){
			return null;
		}
		String[] labels = domain.split("\\.", -1);
		for(String label : labels){
			if(label.length() == 0 || label.length() > 63 || label.startsWith("-") || label.endsWith("-")){
				return null;
			}
			for(int i = 0; i < label.length(); i++){
				char c = label.charAt(i);
				if(!((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '-')){
					return null;
				}
			}
		}
		return domain;
	}
	
	/**
	 * 获取泛解析的主域名，泛解析的域名可能有多个，但是第一个是主域名，使用的，这里拿的就是 AUTO_ASSIGN_DOMAIN 里面的第一个
	 * @return 返回如 wang.market 若没有，返回空字符串""
	 */
	public static String getAssignMainDomain(){
		String domain = SystemUtil.get("AUTO_ASSIGN_DOMAIN");
		if(domain == null){
			return "";
		}
		String[] ds = domain.split(",");
		return ds[0];
	}
	

	/** 主域名优先，其次是全部有效的自动分配域名，最后为多域名插件的附加域名。 */
	public static Set<String> domains(String primary, String prefix, String assigned, Collection<String> aliases) {
		Set<String> names = new LinkedHashSet<>();
		addDomain(names, primary);
		if (prefix != null && !prefix.trim().isEmpty() && assigned != null) {
			for (String base : assigned.split(",")) {
				if (!base.trim().isEmpty()) {
					addDomain(names, prefix.trim() + "." + base.trim());
				}
			}
		}
		for (String alias : aliases) {
			addDomain(names, alias);
		}
		return names;
	}

	private static void addDomain(Set<String> names, String value) {
		if (value == null || value.trim().isEmpty()) {
			return;
		}
		String host = value.trim().replaceFirst("\\.$", "");
		try {
			host = IDN.toASCII(host, IDN.USE_STD3_ASCII_RULES).toLowerCase(Locale.ROOT);
			if (!host.isEmpty() && host.length() <= 253 && !host.matches("[0-9.]+")) {
				names.add(host);
			}
		} catch (IllegalArgumentException ignored) {
			// 历史泛解析配置里个别无效的备选域名不能影响其他正常域名。
		}
	}

	/** 页面生成及后台预览使用与公网同步相同的优先级。 */
	public static String getDomain(Site site) {
		if (site == null) {
			return "";
		}
		SeoDomainBinding binding = null;
		if (site.getId() != null && site.getId() > 0 && SpringUtil.getApplicationContext() != null) {
			binding = SpringUtil.getBean(SeoDomainBinding.class);
		}
		return getDomain(site, SystemUtil.get("AUTO_ASSIGN_DOMAIN"), binding);
	}

	static String getDomain(Site site, String assigned, SeoDomainBinding binding) {
		Set<String> names = domains(site.getBindDomain(), site.getDomain(), assigned, java.util.Collections.emptyList());
		if (binding != null) {
			// 先排除全量同步时归其他站点的域名，避免预览或生成的链接指向其他站点。
			binding.removeSkippedDomains(site.getId(), names);
			if (names.isEmpty()) {
				names = domains(null, null, null, binding.aliases(site.getId()));
				binding.removeSkippedDomains(site.getId(), names);
			}
		}
		return names.isEmpty() ? "" : names.iterator().next();
	}

	/** 预览和本地附件共用访问地址。后台可独立部署，端口由网站服务器提供。 */
	public static String publicUrl(Site site) {
		String domain = getDomain(site);
		return websiteUrl(domain, com.xnx3.wangmarket.system.PublishUtil.getWebsitePort());
	}

	static String websiteUrl(String domain, int port) {
		return domain.isEmpty() ? "" : "http://" + domain + (port == 80 ? "" : ":" + port) + "/";
	}
}
