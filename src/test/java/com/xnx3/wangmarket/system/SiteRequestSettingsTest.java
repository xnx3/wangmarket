package com.xnx3.wangmarket.system;

import com.xnx3.j2ee.vo.BaseVO;
import com.xnx3.wangmarket.admin.service.impl.SeoDomainBinding;
import org.junit.Test;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.mock.web.MockHttpServletRequest;
import static org.junit.Assert.*;

/** 模拟框架保存结果，检查变更类型及同步失败时管理员收到的实际提示。 */
public class SiteRequestSettingsTest {
    private int imports;
    private int settings;
    private final SiteRequestSettings advice = new SiteRequestSettings(new SeoDomainBinding(null, null) {
        @Override public BaseVO syncAll() {
            imports++;
            return BaseVO.success();
        }

        @Override public BaseVO syncSystem() {
            settings++;
            return BaseVO.failure("域名冲突");
        }
    });

    private BaseVO save(String key, BaseVO result) {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/admin/system/variableSave.do");
        request.setParameter("name", key);
        return advice.beforeBodyWrite(result, null, null, null, new ServletServerHttpRequest(request), null);
    }

    @Test
    public void skipsUnrelatedOrRejectedSettings() {
        save("AUTO_ASSIGN_DOMAIN", BaseVO.failure("保存失败"));
        save("SITE_NAME", BaseVO.success());
        assertEquals(0, imports);
        assertEquals(0, settings);
    }

    @Test
    public void reportsConflictAndOnlyReimportsForWildcard() {
        assertEquals(BaseVO.SUCCESS, save("AUTO_ASSIGN_DOMAIN", BaseVO.success()).getResult());
        BaseVO response = save("MASTER_SITE_URL", BaseVO.success());
        assertTrue(response.getInfo().contains("域名冲突"));
        assertEquals(1, settings);
        assertEquals(1, imports);
    }
}
