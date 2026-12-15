package com.xnx3.wangmarket.admin.init;

import javax.servlet.ServletContext;

import org.springframework.stereotype.Component;
import org.springframework.web.context.ServletContextAware;

import com.baidu.ueditor.ActionEnter;
import com.xnx3.wangmarket.admin.util.UEditorActionEnter;

/** 由 UEditor 组件提供统一的 JSP，Wangmarket 启动时为当前应用注册站点上传逻辑。 */
@Component
public class UEditorInitializer implements ServletContextAware {
	@Override
	public void setServletContext(ServletContext context) {
		ActionEnter.registerHandler(context, (request, response, rootPath) -> {
			response.setContentType(request.getParameter("callback") == null
					? "application/json; charset=UTF-8" : "application/javascript; charset=UTF-8");
			response.setHeader("X-Content-Type-Options", "nosniff");
			// 每次请求单独创建处理器，沿用编辑器 exec() 对回调名称的检查。
			return new UEditorActionEnter(request, rootPath).exec();
		});
	}
}
