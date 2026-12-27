package com.xnx3.wangmarket.admin.service.impl;

import com.xnx3.wangmarket.admin.entity.Site;
import org.junit.Test;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionSynchronizationUtils;
import static org.junit.Assert.assertEquals;

public class SiteRemovalListenerTest {
    private int withdrawn;
    private final SiteRemovalListener listener = new SiteRemovalListener() {
        @Override void withdraw(int siteId) {
            withdrawn = siteId;
        }
    };

    @Test
    public void withdrawsOnlyAfterCommit() {
        Site site = new Site();
        site.setId(42);
        TransactionSynchronizationManager.initSynchronization();
        try {
            listener.removed(site);
            assertEquals(0, withdrawn);
            TransactionSynchronizationUtils.triggerAfterCommit();
            assertEquals(42, withdrawn);
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    public void rollbackPreservesRoutes() {
        Site site = new Site();
        site.setId(43);
        TransactionSynchronizationManager.initSynchronization();
        try {
            listener.removed(site);
            TransactionSynchronizationUtils.triggerAfterCompletion(
                    org.springframework.transaction.support.TransactionSynchronization.STATUS_ROLLED_BACK);
            assertEquals(0, withdrawn);
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }
}
