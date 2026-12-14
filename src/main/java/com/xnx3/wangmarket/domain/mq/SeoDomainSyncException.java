package com.xnx3.wangmarket.domain.mq;

import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import com.xnx3.j2ee.vo.BaseVO;

/** 多域名插件沿用原有 JSON 返回格式，明确提示数据库保存与公网同步的结果。 */
public class SeoDomainSyncException extends RuntimeException {
	private static final long serialVersionUID = 1L;

	SeoDomainSyncException(String message) {
		super(message);
	}

@RestControllerAdvice(basePackages = "com.xnx3.wangmarket.plugin.moreDomain")
	public static class Handler {
		@ExceptionHandler(SeoDomainSyncException.class)
		public BaseVO handle(SeoDomainSyncException error) {
			return BaseVO.failure(error.getMessage());
		}
	}
}
