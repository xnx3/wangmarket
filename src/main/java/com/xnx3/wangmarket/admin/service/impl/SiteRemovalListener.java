package com.xnx3.wangmarket.admin.service.impl;

import javax.persistence.PostRemove;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import com.xnx3.j2ee.util.ConsoleUtil;
import com.xnx3.j2ee.util.SpringUtil;
import com.xnx3.j2ee.vo.BaseVO;
import com.xnx3.wangmarket.admin.entity.Site;

/** 各后台共用 Site 实体。只在实体实际删除且事务提交后撤销全部域名，解绑不会触发。 */
public class SiteRemovalListener {
    @PostRemove
    public void removed(Site site) {
        int siteId = site.getId();
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                withdraw(siteId);
            }
        });
    }

    void withdraw(int siteId) {
        BaseVO result = SpringUtil.getBean(SeoDomainBinding.class).delete(siteId);
        if (result.getResult() != BaseVO.SUCCESS) {
            ConsoleUtil.error("站点 " + siteId + " 已删除，撤销网站访问失败：" + result.getInfo());
        }
    }
}
