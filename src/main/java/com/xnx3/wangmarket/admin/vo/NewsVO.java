package com.xnx3.wangmarket.admin.vo;

import com.xnx3.j2ee.vo.BaseVO;
import com.xnx3.wangmarket.admin.entity.News;

/**
 * 信息相关
 * @author 管雷鸣
 */
public class NewsVO extends BaseVO {
	private News news;
	/** 文章已删除但公网页面未清理时，提供后台显示的具体原因。 */
	private String pageCleanupWarning;

	public News getNews() {
		return news;
	}

	public void setNews(News news) {
		this.news = news;
	}

	public String getPageCleanupWarning() {
		return pageCleanupWarning;
	}

	public void setPageCleanupWarning(String pageCleanupWarning) {
		this.pageCleanupWarning = pageCleanupWarning;
	}
}
