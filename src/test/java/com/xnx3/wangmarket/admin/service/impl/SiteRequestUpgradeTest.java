package com.xnx3.wangmarket.admin.service.impl;

import static org.junit.Assert.*;
import java.io.IOException;
import java.util.*;
import org.junit.Test;

public class SiteRequestUpgradeTest {
    private static final String URL = "https://example.org/v7.5/site-request?x=1&name=test";
    private final List<String> steps = new ArrayList<>();

    private String failure(String... failures) throws Exception {
        try {
            SiteRequestUpgrade.upgrade(URL, (step, command) -> {
                steps.add(step);
                if (Arrays.asList(failures).contains(step)) {
                    throw new IOException(step + "异常");
                }
            });
            fail("升级失败必须通知调用脚本");
            return "";
        } catch (IOException expected) {
            return expected.getMessage();
        }
    }

    @Test
    public void failedBackupLeavesOriginalRunning() throws Exception {
        assertTrue(failure("备份当前程序").contains("备份当前程序"));
        assertEquals(Arrays.asList("下载新程序", "备份当前程序", "清理临时文件"), steps);
    }

    @Test
    public void failedStartupRestoresAndChecksOldProgramButStillFailsUpgrade() throws Exception {
        assertTrue(failure("启动并检查新程序").contains("已恢复"));
        assertEquals("启动并检查原程序", steps.get(steps.size() - 1));
    }

    @Test
    public void reportsBothErrorsWhenRollbackFails() throws Exception {
        String error = failure("启动并检查新程序", "启动并检查原程序");
        assertTrue(error.contains("启动并检查新程序异常"));
        assertTrue(error.contains("启动并检查原程序异常"));
    }

    @Test
    public void downloadsOnTargetThenChecksTheNewProgram() throws Exception {
        SiteRequestUpgrade.upgrade(URL, (step, command) -> {
            if (steps.isEmpty()) {
                assertTrue(command.contains("'" + URL + "'"));
                assertTrue(command.contains("setcap cap_net_bind_service=+ep"));
            }
            steps.add(step);
        });
        assertEquals(Arrays.asList("下载新程序", "备份当前程序", "替换程序", "启动并检查新程序"), steps);
    }
}
