package com.xnx3.wangmarket.domain;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Component;

import com.xnx3.Lang;
import com.xnx3.j2ee.util.ConsoleUtil;
import com.xnx3.j2ee.util.SpringUtil;
import com.xnx3.wangmarket.domain.bean.SimpleSite;
import com.xnx3.j2ee.vo.BaseVO;
import com.xnx3.wangmarket.admin.service.impl.SeoDomainBinding;

/**
 * 项目启动初始化，从数据库加载域名列表缓存到内存
 * @author 管雷鸣
 */
@Component
public class InitLoadDomainByDB implements com.xnx3.j2ee.pluginManage.interfaces.DatabaseLoadFinishInterface{
	private static final Map<Integer, SimpleSite> sitesById = new HashMap<Integer, SimpleSite>();
	
	/**
	 * 启动项目时，进行域名绑定，从数据库中取域名相关数据
	 */
	public void domainBind(){
		ConsoleUtil.log(" domainBind start ... ");
		refreshSites(null);
		ConsoleUtil.info("共缓存二级域名："+G.getDomainSize()+"个， 绑定域名："+G.getBindDomainSize()+"个");
	}

	// 启动加载和单站刷新共用锁，确保先读出的数据库记录不会在后一个刷新结束后再写回。
	static synchronized void refreshSites(Integer siteId){
		String sql = "SELECT id,client,domain,bind_domain,state,template_id,expiretime FROM site";
		if(siteId != null){
			sql += " WHERE id = " + siteId;
		}
		List<Map<String, Object>> list = SpringUtil.getSqlService().findMapBySqlQuery(sql);
		for(Map<String, Object> map : list){
			int id = Integer.parseInt(map.get("id").toString());
			String domain = map.get("domain") == null ? "" : map.get("domain").toString();
			String bindDomain = map.get("bind_domain") == null ? "" : map.get("bind_domain").toString();
			SimpleSite ss = sitesById.get(id);
			if(ss == null){
				ss = new SimpleSite();
				ss.setSiteid(id);
				sitesById.put(id, ss);
			}else{
				if(!domain.equals(ss.getDomain())){
					G.domainSiteMap.remove(ss.getDomain(), ss);
				}
				if(!bindDomain.equals(ss.getBindDomain())){
					G.bindDomainSiteMap.remove(ss.getBindDomain(), ss);
				}
			}
			ss.setDomain(domain);
			ss.setBindDomain(bindDomain);
			ss.setClient(map.get("client") != null? Lang.stringToInt(map.get("client").toString(), 1):1);
			ss.setState((short) (map.get("state") == null ? 1:Lang.stringToInt(map.get("state").toString(), 1)));
			Object expiretime = map.get("expiretime");
			ss.setExpiretime(expiretime == null ? null : Lang.stringToInt(expiretime.toString(), 0));
			Object templateIdObj = map.get("template_id");
			ss.setTemplateId(templateIdObj == null ? 0 : Lang.stringToInt(templateIdObj.toString(), 0));
			if(!ss.getDomain().isEmpty()){
				G.putDomain(ss.getDomain(), ss);
			}
			if(!ss.getBindDomain().isEmpty()){
				G.putBindDomain(ss.getBindDomain(), ss);
			}
		}
	}

	@Override
	public void databaseLoadFinish() {
		domainBind();
		try {
			com.xnx3.wangmarket.admin.service.impl.SiteRequestInstaller.websitePort();
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return;
		} catch (java.io.IOException | com.jcraft.jsch.JSchException e) {
			ConsoleUtil.error("读取公网端口失败：" + e.getMessage());
		}
		try {
			syncOnStartup(SpringUtil.getBean(SeoDomainBinding.class), System.getenv("WANGMARKET_UPGRADE_SYNC_MARKER"));
		} catch (IOException | RuntimeException e) {
			ConsoleUtil.error("启动时同步网站访问配置失败：" + e.getMessage());
		}
	}

	/** 仅首次升级启动 Tomcat 时，脚本会传入本次备份目录下的专用标记路径。 */
	static void syncOnStartup(SeoDomainBinding binding, String marker) throws IOException {
		BaseVO system = binding.syncSystem();
		if (system.getResult() != BaseVO.SUCCESS) {
			ConsoleUtil.error(system.getInfo());
		}
		BaseVO sites = binding.syncAll();
		if (sites.getResult() != BaseVO.SUCCESS) {
			ConsoleUtil.error(sites.getInfo());
		}
		// 系统入口单独写入也会生成 sites.json。必须等待所有批次完成，空站点表同样有效。
		if (marker != null && !marker.isEmpty() && system.getResult() == BaseVO.SUCCESS && sites.getResult() == BaseVO.SUCCESS) {
			Files.createFile(Paths.get(marker));
		}
	}
	
}
