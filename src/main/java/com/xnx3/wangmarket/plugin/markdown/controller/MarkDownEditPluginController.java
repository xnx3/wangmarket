package com.xnx3.wangmarket.plugin.markdown.controller;

import java.io.IOException;
import java.io.PrintWriter;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import net.sf.json.JSONObject;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.RequestMapping;

import com.xnx3.j2ee.pluginManage.controller.BasePluginController;
import com.xnx3.j2ee.util.AttachmentUtil;
import com.xnx3.j2ee.vo.UploadFileVO;
import com.xnx3.wangmarket.admin.entity.Site;
import com.xnx3.wangmarket.admin.service.impl.SeparatedSitePublisher;
import com.xnx3.wangmarket.admin.util.ActionLogUtil;
import com.xnx3.wangmarket.admin.util.SessionUtil;
import com.xnx3.wangmarket.system.PublishUtil;

/**
 * markdown上传，v4.3版本转移至plugin下
 * @author 管雷鸣
 */
@Controller
@RequestMapping("/plugin/markdown/")
public class MarkDownEditPluginController extends BasePluginController {
	
	/**
	 * 上传图片接口
	 */
	@RequestMapping("uploadImage${url.suffix}")
	public void uploadImage(Model model,HttpServletRequest request, HttpServletResponse response){
		JSONObject json = new JSONObject();
		UploadFileVO uploadFileVO = new UploadFileVO();
		Site site = SessionUtil.getSite();
		String domainError = PublishUtil.getAttachmentUploadError(site);
		if(site == null){
			json.put("success", 0);
			json.put("success", "请先登录");
		}else if (domainError != null) {
			json.put("success", 0);
			json.put("message", domainError);
		}else{
			uploadFileVO = AttachmentUtil.uploadImage("site/"+site.getId()+"/news/", request, "editormd-image-file", 0);
			// Markdown 会直接把返回地址写入正文，使用与文章头图一致的公网同步结果。
			SeparatedSitePublisher.syncUploadedImage(site.getId(), uploadFileVO);
			if(uploadFileVO.getResult() == UploadFileVO.SUCCESS){
				json.put("success", 1);
				json.put("message", "上传成功");
				json.put("url", uploadFileVO.getUrl());
				//上传成功，写日志
				ActionLogUtil.insertUpdateDatabase(request, site.getId(), "CMS模式下，模版页自由上传图片成功："+uploadFileVO.getFileName());
			}else{
				json.put("success", 0);
				json.put("message", uploadFileVO.getInfo());
			}
		}
		
		response.setCharacterEncoding("UTF-8");
		response.setContentType("text/html; charset=utf-8");
		PrintWriter out = null;
		try {
			out = response.getWriter();
			out.append(json.toString());
		} catch (IOException e) {
			e.printStackTrace();
		} finally {
			if (out != null) {
				out.close();
			}
		}
	}
	

	
}
