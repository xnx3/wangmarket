package com.xnx3.wangmarket.domain;

import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.xnx3.j2ee.util.ConsoleUtil;
import com.xnx3.wangmarket.domain.bean.MQBean;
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
				int type = json.getInt("type");
				if(type != MQBean.TYPE_BIND_DOMAIN && type != MQBean.TYPE_DOMAIN
						&& type != MQBean.TYPE_STATE && type != MQBean.TYPE_NEW_SITE
						&& type != MQBean.TYPE_EXPIRETIME){
					return;
				}
				int siteId = json.getJSONObject("simpleSite").getInt("id");
				if(siteId <= 0){
					return;
				}
				// 单机消息在发送方线程执行，等外层事务提交后再读取当前记录。
				if(TransactionSynchronizationManager.isSynchronizationActive()
						&& TransactionSynchronizationManager.isActualTransactionActive()){
					TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
						@Override
						public void afterCommit() {
							InitLoadDomainByDB.refreshSites(siteId);
						}
					});
				}else{
					InitLoadDomainByDB.refreshSites(siteId);
				}
			}
		});
		
	}
	
}

