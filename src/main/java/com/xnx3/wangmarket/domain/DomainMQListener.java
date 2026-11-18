package com.xnx3.wangmarket.domain;

import org.springframework.stereotype.Component;

import com.xnx3.j2ee.util.ConsoleUtil;
import com.xnx3.wangmarket.domain.bean.MQBean;
import com.xnx3.wangmarket.domain.bean.SimpleSite;
import com.xnx3.wangmarket.domain.mq.DomainMQ;
import com.xnx3.wangmarket.domain.mq.ReceiveDomainMQ;

import net.sf.json.JSONObject;

/**
 * MQ消息监听
 * @author 管雷鸣
 *
 */
@Component
public class DomainMQListener {
	public DomainMQListener() {
		ConsoleUtil.info("domain load binddomain MQListener");
		DomainMQ.receive("domain", new ReceiveDomainMQ() {
			public void receive(String content) {
				JSONObject json = JSONObject.fromObject(content);
				JSONObject simpleSiteJson = json.getJSONObject("simpleSite");
				
				int type = json.getInt("type");
				String oldValue = json.optString("oldValue", "");
				SimpleSite snapshot = new SimpleSite();
				snapshot.setBindDomain(simpleSiteJson.optString("bindDomain", ""));
				snapshot.setDomain(simpleSiteJson.optString("domain", ""));
				snapshot.setState((short)simpleSiteJson.getInt("state"));
				snapshot.setClient(simpleSiteJson.getInt("client"));
				snapshot.setSiteid(simpleSiteJson.getInt("id"));
				snapshot.setTemplateId(simpleSiteJson.getInt("templateId"));
				updateCache(type, oldValue, snapshot);
			}
		});
		
	}
	
	// 同一个站点的二级域名和绑定域名共用对象，保留正在使用的会话及插件数据。
	static synchronized void updateCache(int type, String oldValue, SimpleSite snapshot) {
		if(type != MQBean.TYPE_BIND_DOMAIN && type != MQBean.TYPE_DOMAIN
				&& type != MQBean.TYPE_STATE && type != MQBean.TYPE_NEW_SITE){
			return;
		}
		SimpleSite site = G.getDomain(snapshot.getDomain());
		if(site == null || site.getSiteid() != snapshot.getSiteid()){
			site = G.getBindDomain(snapshot.getBindDomain());
		}
		if(oldValue != null && !oldValue.isEmpty() && !"null".equals(oldValue)){
			SimpleSite previous = null;
			if(type == MQBean.TYPE_DOMAIN){
				previous = G.getDomain(oldValue);
				if(previous != null && previous.getSiteid() == snapshot.getSiteid()){
					G.domainSiteMap.remove(oldValue, previous);
				}
			}else if(type == MQBean.TYPE_BIND_DOMAIN){
				previous = G.getBindDomain(oldValue);
				if(previous != null && previous.getSiteid() == snapshot.getSiteid()){
					G.bindDomainSiteMap.remove(oldValue, previous);
				}
			}
			if(previous != null && previous.getSiteid() == snapshot.getSiteid()){
				site = previous;
			}
		}
		if(site == null || site.getSiteid() != snapshot.getSiteid()){
			site = snapshot;
		}
		switch(type){
		case MQBean.TYPE_DOMAIN:
			site.setDomain(snapshot.getDomain());
			break;
		case MQBean.TYPE_BIND_DOMAIN:
			site.setBindDomain(snapshot.getBindDomain());
			break;
		case MQBean.TYPE_STATE:
			site.setState(snapshot.getState());
			break;
		default:
			break;
		}
		if(site.getDomain() != null && !site.getDomain().isEmpty()){
			G.putDomain(site.getDomain(), site);
		}
		if(site.getBindDomain() != null && !site.getBindDomain().isEmpty()){
			G.putBindDomain(site.getBindDomain(), site);
		}
	}
}

