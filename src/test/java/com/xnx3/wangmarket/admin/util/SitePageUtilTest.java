package com.xnx3.wangmarket.admin.util;

import static org.junit.Assert.*;
import org.junit.Test;

public class SitePageUtilTest {
    @Test
    public void onlyExactHomeCodeIsReservedWhenSavingTheColumnItself() {
        for (String code : new String[] {"index", "Index", "INDEX", " index "}) {
            assertTrue(SitePageUtil.reservedColumn(code));
        }
        assertFalse(SitePageUtil.reservedColumn("index-news"));
        assertNull(SitePageUtil.columnCodeError("父栏目代码", "index"));
        assertTrue(SitePageUtil.isSafeRelativePath("index.html"));
    }
}
