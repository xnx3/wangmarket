package com.xnx3.wangmarket.admin.service.impl;

import static org.junit.Assert.*;

import java.lang.reflect.Field;
import java.util.Map;
import javax.persistence.EntityManager;
import org.hibernate.SessionFactory;
import org.hibernate.cfg.Configuration;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import com.xnx3.j2ee.dao.SqlDAO;
import com.xnx3.wangmarket.admin.entity.News;
import com.xnx3.wangmarket.admin.entity.NewsData;
import com.xnx3.wangmarket.admin.entity.SiteColumn;

/** 用真实 Hibernate 映射执行批量语句。只创建查询涉及的字段，避免依赖生产库的 MySQL 建表语法。 */
public class ColumnDeletionTest {
    private final SiteColumnServiceImpl service = new SiteColumnServiceImpl();
    private final SiteColumn column = new SiteColumn();
    private SessionFactory factory;
    private EntityManager em;

    @Before
    public void setUp() throws Exception {
        factory = new Configuration().addAnnotatedClass(News.class).addAnnotatedClass(NewsData.class)
                .addAnnotatedClass(SiteColumn.class)
                .setProperty("hibernate.connection.url", "jdbc:h2:mem:column;MODE=MySQL;NON_KEYWORDS=RANK")
                .setProperty("hibernate.dialect", "org.hibernate.dialect.H2Dialect").buildSessionFactory();
        em = factory.createEntityManager();
        em.getTransaction().begin();
        sql("create table news(id int primary key, siteid int, cid int, html_name varchar(50))");
        sql("create table news_data(id int primary key references news(id))");
        sql("create table site_column(id int primary key)");
        sql("insert into site_column values(7)");
        sql("insert into news select x, 1, 7, null from system_range(1,10001)");
        sql("update news set html_name='article' where id=1");
        sql("insert into news values (10002,2,7,null),(10003,1,8,null)");
        sql("insert into news_data select id from news");
        em.getTransaction().commit();
        column.setId(7);
        column.setSiteid(1);
        column.setType(SiteColumn.TYPE_LIST);
        // 仅接入本测试的数据库连接，查询及事务均由实际的持久化引擎执行。
        Field field = SiteColumnServiceImpl.class.getDeclaredField("sqlDAO");
        field.setAccessible(true);
        field.set(service, new SqlDAO() {
            @Override
            public EntityManager getEntityManager() {
                return em;
            }

            @Override
            public void delete(Object entity) {
                assertSame(column, entity);
                sql("delete from site_column where id=7");
            }
        });
    }

    private void sql(String statement) {
        em.createNativeQuery(statement).executeUpdate();
    }

    private int count(String table) {
        return ((Number) em.createNativeQuery("select count(*) from " + table).getSingleResult()).intValue();
    }

    @After
    public void close() {
        if (em != null) {
            if (em.getTransaction().isActive()) {
                em.getTransaction().rollback();
            }
            em.close();
        }
        if (factory != null) {
            factory.close();
        }
    }

    @Test
    public void deletesOnlySelectedColumnAndReturnsActualPageNames() {
        em.getTransaction().begin();
        Map<Integer, String> pages = service.deleteColumn(column);
        em.getTransaction().commit();
        assertEquals(10001, pages.size());
        assertEquals("article", pages.get(1));
        assertEquals("10001", pages.get(10001));
        assertEquals(0, count("site_column"));
        assertEquals(2, count("news"));
        assertEquals(2, count("news_data"));
        assertEquals(2, count("news where id in (10002,10003)"));
    }

    @Test
    public void rollsBackBodyDeletionIfArticleDeletionFails() {
        em.getTransaction().begin();
        sql("create table blocked(id int references news(id))");
        sql("insert into blocked values(1)");
        em.getTransaction().commit();
        em.getTransaction().begin();
        try {
            service.deleteColumn(column);
            fail("测试外键应阻止删除文章");
        } catch (javax.persistence.PersistenceException expected) {
            em.getTransaction().rollback();
        }
        assertEquals(1, count("site_column"));
        assertEquals(10003, count("news"));
        assertEquals(10003, count("news_data"));
    }
}
