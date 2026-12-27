package com.xnx3.wangmarket.admin.controller;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import javax.annotation.Resource;
import javax.servlet.http.HttpServletRequest;
import org.apache.commons.configuration.ConfigurationException;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;
import com.jcraft.jsch.JSchException;
import com.jcraft.jsch.SftpException;
import com.xnx3.FileUtil;
import com.xnx3.j2ee.Global;
import com.xnx3.j2ee.util.ActionLogUtil;
import com.xnx3.j2ee.util.AttachmentUtil;
import com.xnx3.j2ee.util.ConsoleUtil;
import com.xnx3.j2ee.util.SystemUtil;
import com.xnx3.j2ee.service.SqlService;
import com.xnx3.j2ee.service.SystemService;
import com.xnx3.j2ee.vo.BaseVO;
import com.xnx3.wangmarket.admin.service.impl.SiteRequestInstaller;
import com.xnx3.wangmarket.admin.service.impl.SeoDomainBinding;
import com.xnx3.wangmarket.system.PublishConfig;
import com.xnx3.wangmarket.system.PublishUtil;

import cn.zvo.fileupload.framework.springboot.FileUpload;
import cn.zvo.fileupload.framework.springboot.FileUploadUtil;

/**
 * IW 快速开发底层架构的安装，比如，阿里云各种产品如OSS、日志服务等的创建等
 * 
 * OSS
 * 		创建Bucket
 * 日志服务
 * 		创建project
 * 		创建logstore
 * 		设置索引等
 * 发信的邮箱设置
 * 		帐号、密码等
 * 智能文本过滤服务
 * 
 * @author 管雷鸣
 */
@Controller
@RequestMapping("/install/")
public class InstallController_ extends BaseController {
	private static String jinzhianzhuang = "您已经安装过了，系统已禁止再次安装。如果您想继续安装，可进入总管理后台，找到系统设置-系统变量,将变量 IW_AUTO_INSTALL_USE 的值设置为 true ，即可再次进行安装。";

	@Resource
	private SqlService sqlService;
	@Resource
	private SystemService systemService;
	@Resource
	private SeoDomainBinding binding;
	
	/**
	 * 安装首页
	 */
	@RequestMapping("/index${url.suffix}")
	public String index(HttpServletRequest request, Model model){
		if (!"true".equals(SystemUtil.get("IW_AUTO_INSTALL_USE"))) {
			return error(model, jinzhianzhuang, "login.do");
		}
		ActionLogUtil.insert(request, "进入install安装首页");
		return "domain/welcome";
	}
	

	
	/** 先确定整套系统的默认发布方式，再选择图片等附件的存储方式。 */
	@RequestMapping(value = "/deployment${url.suffix}", method = RequestMethod.GET)
	public String deployment(HttpServletRequest request, Model model) {
		if (!"true".equals(SystemUtil.get("IW_AUTO_INSTALL_USE"))) {
			return error(model, jinzhianzhuang, "login.do");
		}
		model.addAttribute("separated", PublishUtil.getPublishType(null) == PublishUtil.TYPE_SEO);
		return "/install/deployment";
	}

	/** 与两个完成安装的入口互斥，避免等待远端安装时被其他窗口提前关闭向导。 */
	@RequestMapping(value = "/deployment${url.suffix}", method = RequestMethod.POST, consumes = "application/json")
	@ResponseBody
	public synchronized BaseVO configureDeployment(HttpServletRequest request, @RequestBody Map<String, String> form) {
		if (!"true".equals(SystemUtil.get("IW_AUTO_INSTALL_USE"))) {
			return error(jinzhianzhuang);
		}
		String mode = form.get("mode");
		boolean testOnly = "test".equals(form.get("action"));
		if (!testOnly && !"install".equals(form.get("action"))) {
			return error("请选择测试连接或安装");
		}
		if (!"combined".equals(mode) && !"separated".equals(mode)) {
			return error("请选择部署方式");
		}
		PublishConfig config;
		try {
			if ("separated".equals(mode)) {
				config = new PublishConfig(mode, form.get("host"), form.get("port"),
						form.get("username"), form.get("password"));
				String message = SiteRequestInstaller.prepare(config, testOnly);
				if (testOnly) {
					return BaseVO.success(message);
				}
			} else {
				if (testOnly) {
					return error("同机部署无需测试 SSH 连接");
				}
				config = new PublishConfig(mode, null, null, null);
			}
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return error("安装已中断，请重新测试连接");
		} catch (JSchException e) {
			return error("SSH 连接失败，请检查服务器地址、SSH 登录端口号、账号和密码");
		} catch (SftpException e) {
			return error("SFTP 上传失败，请检查服务器的 SFTP 支持和目录权限");
		} catch (IOException e) {
			return error(e.getMessage() == null ? "部署未完成，请检查下载和配置文件写入权限" : e.getMessage());
		}
		try {
			config.save();
			request.getSession().removeAttribute("directAdmin");
			return success();
		} catch (IOException e) {
			return error("保存部署配置失败，请确认 application.properties 所在目录可写后重试");
		}
	}

	/** 分离部署确认网站服务器后再设置后台访问方式。重新选择服务器时清除上次选择。 */
	@RequestMapping(value = "/adminAccess${url.suffix}", method = RequestMethod.GET)
	public String adminAccess(Model model) {
		if (!"true".equals(SystemUtil.get("IW_AUTO_INSTALL_USE")) || PublishUtil.getPublishType(null) != PublishUtil.TYPE_SEO) {
			return error(model, jinzhianzhuang, "login.do");
		}
		model.addAttribute("websiteHost", PublishUtil.getConfig().host);
		return "/install/adminAccess";
	}

	@RequestMapping(value = "/adminAccess${url.suffix}", method = RequestMethod.POST)
	@ResponseBody
	public synchronized BaseVO adminAccess(HttpServletRequest request, @RequestParam("mode") String mode,
			@RequestParam(value = "target", defaultValue = "") String target) {
		if (!"true".equals(SystemUtil.get("IW_AUTO_INSTALL_USE")) || PublishUtil.getPublishType(null) != PublishUtil.TYPE_SEO) {
			return error(jinzhianzhuang);
		}
		boolean direct = "direct".equals(mode);
		if (!direct && (!"public".equals(mode) || target.trim().isEmpty())) {
			return error("请选择后台访问方式并填写转发地址");
		}
		try {
			SiteRequestInstaller.configureAdmin(direct ? "" : target.trim());
			request.getSession().setAttribute("directAdmin", direct);
			return success();
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return error("设置后台访问方式已中断，请重试");
		} catch (IOException | JSchException e) {
			return error(e.getMessage());
		}
	}

	/**
	 * 第二步，选择附件存储方式。
	 * @throws ConfigurationException 
	 */
	@RequestMapping("/selectAttachment${url.suffix}")
	public String selectAttachment(HttpServletRequest request, Model model){
		if(!SystemUtil.get("IW_AUTO_INSTALL_USE").equals("true")){
			return error(model, jinzhianzhuang, "login.do");
		}
		ActionLogUtil.insert(request, "进入install安装-选择存储方式");
		
		model.addAttribute("AttachmentFile_MODE_LOCAL_FILE", AttachmentUtil.MODE_LOCAL_FILE);
		model.addAttribute("AttachmentFile_MODE_ALIYUN_OSS", AttachmentUtil.MODE_ALIYUN_OSS);
		model.addAttribute("separated", PublishUtil.getPublishType(null) == PublishUtil.TYPE_SEO);
		return "/install/selectAttachment";
	}
	
	/**
	 * 服务于第一步，设置当前存储方式（保存）
	 * @throws ConfigurationException 
	 */
	@RequestMapping("/setAttachmentMode${url.suffix}")
	public String setLocalAttachmentFile(HttpServletRequest request, Model model,
			@RequestParam(value = "mode", required = false, defaultValue="") String mode){
		if(!SystemUtil.get("IW_AUTO_INSTALL_USE").equals("true")){
			return error(model, jinzhianzhuang, "login.do");
		}
		
		String m = AttachmentUtil.MODE_LOCAL_FILE;	//默认使用服务器进行存储
		if(mode.equals(AttachmentUtil.MODE_ALIYUN_OSS)){
			//使用阿里云OSS
			m = AttachmentUtil.MODE_ALIYUN_OSS;
		}
		
		int updateRow = sqlService.updateByHql(com.xnx3.j2ee.entity.System.class, "value", m, "name", "ATTACHMENT_FILE_MODE");
//		sqlService.executeSql("update system set value = '"+m+"' WHERE name = 'ATTACHMENT_FILE_MODE'");
		
		//更新缓存
		systemService.refreshSystemCache();
		
		ActionLogUtil.insertUpdateDatabase(request, "进入install安装-设置当前存储方式（保存）");
		
		return redirect("install/systemSet.do");
	}
	

	/**
	 * 第二步，设置项目的系统参数，system中的系统参数，比如网站泛解析的域名，自己的邮箱、访问域名
	 */
	@RequestMapping("/systemSet${url.suffix}")
	public String systemSet(HttpServletRequest request, Model model){
		if(!SystemUtil.get("IW_AUTO_INSTALL_USE").equals("true")){
			return error(model, jinzhianzhuang, "login.do");
		}
		
		//系统访问域名
		String fangwenyuming = SystemUtil.get("MASTER_SITE_URL");
		if(fangwenyuming == null || fangwenyuming.length() < 6){
			fangwenyuming = request.getRequestURL().toString().replace("install/systemSet.do", "");
		}
		
		//附件访问域名
		String fujianyuming = SystemUtil.get("ATTACHMENT_FILE_URL");
		if(fujianyuming == null || fujianyuming.length() < 6){
			fujianyuming = fangwenyuming;
		}
		
		ActionLogUtil.insert(request, "进入install安装-设置项目的系统参数，system中的系统参数，比如网站泛解析的域名，自己的邮箱、访问域名");
		
		model.addAttribute("fangwenyuming", fangwenyuming);
		model.addAttribute("fujianyuming", fujianyuming);
		return "/install/systemSet";
	}
	

	/**
	 * 安装成功页面
	 */
	@RequestMapping("/installSuccess${url.suffix}")
	public String installSuccess(HttpServletRequest request, Model model){
		ActionLogUtil.insert(request, "进入install安装-安装成功页面");
		model.addAttribute("loginUrl", SystemUtil.get("MASTER_SITE_URL") + "login.do");
		return "/install/installSuccess";
	}
	
	/**
	 * 自删除,将此installController.class删除掉
	 */
	@RequestMapping("/delete${url.suffix}")
	public String delete(HttpServletRequest request, Model model){
		java.net.URL classResource = this.getClass().getResource("InstallController_.class");
		if(classResource == null) {
			return error(model, "未找到安装控制器文件，无法执行删除");
		}
		String thisClassPath = classResource.getPath();
		boolean d = FileUtil.deleteFile(thisClassPath);
		if(d){
			ActionLogUtil.insert(request, "进入install安装-自删除,将此installController.class删除掉");
			return success(model, "安装文件已删除！登录后台 /login.do 使用吧", "/login.do");
		}else{
			return error(model, "删除失败，可能文件已删除了");
		}
	}
	
	

	/**
	 * 设置域名，v4.11 增加
	 */
	@RequestMapping("/domainSet${url.suffix}")
	public String domainSet(HttpServletRequest request, Model model){
		if(!SystemUtil.get("IW_AUTO_INSTALL_USE").equals("true")){
			return error(model, jinzhianzhuang, "login.do");
		}
		
		//系统访问域名
		String autoAssignDomain = SystemUtil.get("AUTO_ASSIGN_DOMAIN");
		if(autoAssignDomain == null || autoAssignDomain.length() < 4){
			autoAssignDomain = "";
		}
		
		ActionLogUtil.insert(request, "进入install安装-设置域名");
		model.addAttribute("autoAssignDomain", autoAssignDomain);
		// 分离部署必须使用刚通过连接检查并保存的网站服务器 IP。
		model.addAttribute("websiteHost", PublishUtil.getPublishType(null) == PublishUtil.TYPE_SEO
				? PublishUtil.getConfig().host : request.getServerName());
		return "/install/domainSet";
	}
	

	/** 直接管理使用当前安装入口，公网管理和附件使用网站服务器监听的端口。 */
	static String adminUrl(boolean direct, String requestUrl, String domain, int port) {
		if (direct) {
			return java.net.URI.create(requestUrl).resolve("/").toString();
		}
		return "http://admin." + domain + (port == 80 ? "" : ":" + port) + "/";
	}

	/**
	 * 域名更改保存 v4.11增加
	 */
	@RequestMapping(value="/domainSetSave${url.suffix}", method = RequestMethod.POST)
	@ResponseBody
	public synchronized BaseVO domainSetSave(HttpServletRequest request,
			@RequestParam(value = "autoAssignDomain", required = false, defaultValue="") String autoAssignDomain
			){
		if(!SystemUtil.get("IW_AUTO_INSTALL_USE").equals("true")){
			return error(jinzhianzhuang);
		}
		
		if(autoAssignDomain.length() < 3){
			return error("请正确设置您的域名");
		}
		
		//将其存入system数据表
		boolean separated = PublishUtil.getPublishType(null) == PublishUtil.TYPE_SEO;
		Object direct = request.getSession().getAttribute("directAdmin");
		if (separated && direct == null) {
			return error("请先选择管理后台访问方式");
		}
		int websitePort;
		try {
			websitePort = SiteRequestInstaller.websitePort();
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return error("读取网站访问端口已中断");
		} catch (IOException | JSchException e) {
			return error(e.getMessage());
		}
		String adminDomain = adminUrl(separated && Boolean.TRUE.equals(direct),
				request.getRequestURL().toString(), autoAssignDomain, websitePort);
		String cdnDomain = "//cdn." + autoAssignDomain + (websitePort == 80 ? "" : ":" + websitePort) + "/";
		
		int updateRow = sqlService.updateByHql(com.xnx3.j2ee.entity.System.class, "value", adminDomain, "name", "MASTER_SITE_URL");
//		sqlService.executeSql("update system set value = '"+adminDomain+"' WHERE name = 'MASTER_SITE_URL'");
		
		updateRow = sqlService.updateByHql(com.xnx3.j2ee.entity.System.class, "value", autoAssignDomain, "name", "AUTO_ASSIGN_DOMAIN");
		//sqlService.executeSql("update system set value = '"+autoAssignDomain+"' WHERE name = 'AUTO_ASSIGN_DOMAIN'");
		
		if(SystemUtil.get("ATTACHMENT_FILE_MODE").equalsIgnoreCase(AttachmentUtil.MODE_LOCAL_FILE)) {
			//本地存储，才会配置默认的附件域名
			updateRow = sqlService.updateByHql(com.xnx3.j2ee.entity.System.class, "value", cdnDomain, "name", "ATTACHMENT_FILE_URL");
//			sqlService.executeSql("update system set value = '//cdn."+autoAssignDomain+"/' WHERE name = 'ATTACHMENT_FILE_URL'");
			
			//更新附件域名的内存缓存
			AttachmentUtil.netUrl = cdnDomain;
			FileUploadUtil.fileupload.setDomain(cdnDomain);
		}
		
		// 先刷新实际存储及入口，失败时保留安装向导供用户修正并重试。
		systemService.refreshSystemCache();
		BaseVO synced = binding.syncSystem();
		if (synced.getResult() == BaseVO.SUCCESS) {
			synced = binding.syncAll();
		}
		if (synced.getResult() != BaseVO.SUCCESS) {
			return error(synced.getInfo());
		}

		//到这一步就结束了，在此禁用install安装
		updateRow = sqlService.updateByHql(com.xnx3.j2ee.entity.System.class, "value", "false", "name", "IW_AUTO_INSTALL_USE");
		//sqlService.executeSql("update system set value = 'false' WHERE name = 'IW_AUTO_INSTALL_USE'");
		//手动刷新缓存
		Global.system.put("IW_AUTO_INSTALL_USE", "false");
		Global.system.put("AUTO_ASSIGN_DOMAIN", autoAssignDomain);
		Global.system.put("MASTER_SITE_URL", adminDomain);
		
		//更新缓存
		systemService.refreshSystemCache();
		ActionLogUtil.insertUpdateDatabase(request, "进入install安装-域名更改保存", autoAssignDomain);
		return success();
	}
	
	/**
	 * 设置域名为测试使用的，只为快速测试体验而设置的域名
	 * @param host 传入格式如 localhost:8080   这里也是在安装界面用js 的 window.location.host 获取到的值
	 */
	@RequestMapping("/setLocalDomain${url.suffix}")
	public synchronized String setLocalDomain(HttpServletRequest request, Model model,
			@RequestParam(value = "host", required = false, defaultValue="") String host
			){
		if(!SystemUtil.get("IW_AUTO_INSTALL_USE").equals("true")){
			return error(model, jinzhianzhuang, "login.do");
		}
		
		//获取域名 ，格式如 http://www.leimingyun.com/
//		String domain = request.getRequestURL().toString().replace("install/setLocalDomain.do", "");
		
		ConsoleUtil.info("快速测试体验，域名自动获取："+host);
		
		//将其存入system数据表
		int updateRow = sqlService.updateByHql(com.xnx3.j2ee.entity.System.class, "value", "http://"+host+"/", "name", "MASTER_SITE_URL");
//		sqlService.executeSql("update system set value = 'http://"+host+"/' WHERE name = 'MASTER_SITE_URL'");
//		sqlService.executeSql("update system set value = 'http://"+host+"/' WHERE name = 'ATTACHMENT_FILE_URL'");
		
		updateRow = sqlService.updateByHql(com.xnx3.j2ee.entity.System.class, "value", "", "name", "AUTO_ASSIGN_DOMAIN");
		//sqlService.executeSql("update system set value = '' WHERE name = 'AUTO_ASSIGN_DOMAIN'");
		
		if(SystemUtil.get("ATTACHMENT_FILE_MODE").equalsIgnoreCase(AttachmentUtil.MODE_LOCAL_FILE)) {
			//本地存储，才会配置默认的附件域名
			updateRow = sqlService.updateByHql(com.xnx3.j2ee.entity.System.class, "value", "http://"+host+"/", "name", "ATTACHMENT_FILE_URL");
			//sqlService.executeSql("update system set value = 'http://"+host+"/' WHERE name = 'ATTACHMENT_FILE_URL'");
			
			//更新附件域名的内存缓存
			AttachmentUtil.setNetUrl("http://"+host+"/");
		}
		
		//到这一步就结束了，在此禁用install安装
		updateRow = sqlService.updateByHql(com.xnx3.j2ee.entity.System.class, "value", "false", "name", "IW_AUTO_INSTALL_USE");
		//sqlService.executeSql("update system set value = 'false' WHERE name = 'IW_AUTO_INSTALL_USE'");
		//手动刷新缓存
		Global.system.put("IW_AUTO_INSTALL_USE", "false");
		List<com.xnx3.j2ee.entity.System> list =  sqlService.findAll(com.xnx3.j2ee.entity.System.class);
		
		//更新缓存
		systemService.refreshSystemCache();
		binding.syncSystem();
		ActionLogUtil.insertUpdateDatabase(request, "进入install安装-设置域名为测试使用的，只为快速测试体验而设置的域名");
		return redirect("install/installSuccess.do");
	}
	
}
