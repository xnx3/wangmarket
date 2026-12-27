package com.xnx3.wangmarket.system;

import com.xnx3.j2ee.controller.admin.SystemAdminController;
import com.xnx3.j2ee.vo.BaseVO;
import com.xnx3.wangmarket.admin.service.impl.SeoDomainBinding;
import org.springframework.core.MethodParameter;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyAdvice;

/** 框架完成系统变量保存和内存刷新后，用生效值同步公网入口。只处理系统变量保存接口。 */
@ControllerAdvice(assignableTypes = SystemAdminController.class)
public class SiteRequestSettings implements ResponseBodyAdvice<BaseVO> {
    private final SeoDomainBinding binding;

    public SiteRequestSettings(SeoDomainBinding binding) {
        this.binding = binding;
    }

    @Override
    public boolean supports(MethodParameter parameter, Class<? extends HttpMessageConverter<?>> converter) {
        return "variableSave".equals(parameter.getMethod().getName());
    }

    @Override
    public BaseVO beforeBodyWrite(BaseVO result, MethodParameter parameter, MediaType contentType,
            Class<? extends HttpMessageConverter<?>> converter, ServerHttpRequest request, ServerHttpResponse response) {
        if (result == null || result.getResult() != BaseVO.SUCCESS) {
            return result;
        }
        String key = ((ServletServerHttpRequest) request).getServletRequest().getParameter("name");
        try {
            BaseVO sync;
            if ("AUTO_ASSIGN_DOMAIN".equals(key)) {
                // 泛解析后缀影响所有站点。后台主机和附件地址仅更新系统入口。
                sync = binding.syncAll();
            } else if ("MASTER_SITE_URL".equals(key) || "ATTACHMENT_FILE_URL".equals(key)
                    || "ATTACHMENT_FILE_MODE".equals(key)) {
                sync = binding.syncSystem();
            } else {
                return result;
            }
            return sync.getResult() == BaseVO.SUCCESS ? result : failed(sync.getInfo());
        } catch (RuntimeException e) {
            return failed(e.getMessage());
        }
    }

    private BaseVO failed(String reason) {
        return BaseVO.failure("系统变量已保存，网站访问服务同步失败：" + reason);
    }
}
