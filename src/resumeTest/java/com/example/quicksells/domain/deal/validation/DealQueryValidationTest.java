package com.example.quicksells.domain.deal.validation;

import com.example.quicksells.domain.deal.entity.Deal;
import com.example.quicksells.domain.deal.model.response.DealGetAllQueryResponse;
import com.example.quicksells.domain.deal.repository.DealCustomRepositoryImpl;
import com.querydsl.jpa.impl.JPAQueryFactory;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.SessionFactory;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.orm.jpa.LocalContainerEntityManagerFactoryBean;
import org.springframework.orm.jpa.vendor.HibernateJpaVendorAdapter;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Reproducible comparison on today's schema, not a replay of the historical measurement.
 * Baseline reconstructs the per-row lazy loading approach using the current entity mappings.
 * Optimized invokes the existing repository implementation unchanged.
 * Only a disposable local MySQL instance, synthetic records, no production API/credentials.
 */
@SpringJUnitConfig(DealQueryValidationTest.Config.class)
class DealQueryValidationTest {
    static final int COUNT = 50_000, SIZE = 100, REPEATS = 10, WARMUP = 2;
    static final int[] PAGES = {0, 249, 499};

    @Configuration
    static class Config {
        @Bean(destroyMethod = "close")
        HikariDataSource dataSource() {
            var config = new HikariConfig();
            var password = System.getenv("QUICKSELLS_QUERY_DB_PASSWORD");
            if (password == null || password.isBlank()) throw new IllegalStateException("Disposable test DB password required");
            config.setJdbcUrl("jdbc:mysql://127.0.0.1:33068/quicksells_query?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC");
            config.setUsername("query_test");
            config.setPassword(password);
            config.setMaximumPoolSize(4);
            return new HikariDataSource(config);
        }

        @Bean
        LocalContainerEntityManagerFactoryBean entityManagerFactory(HikariDataSource ds) {
            var factory = new LocalContainerEntityManagerFactoryBean();
            factory.setDataSource(ds);
            factory.setPackagesToScan(
                "com.example.quicksells.domain.deal.entity",
                "com.example.quicksells.domain.appraise.entity",
                "com.example.quicksells.domain.auction.entity",
                "com.example.quicksells.domain.item.entity",
                "com.example.quicksells.domain.user.entity");
            factory.setJpaVendorAdapter(new HibernateJpaVendorAdapter());
            factory.setJpaPropertyMap(Map.of(
                "hibernate.hbm2ddl.auto", "create-drop",
                "hibernate.jdbc.time_zone", "UTC",
                "hibernate.physical_naming_strategy", "org.hibernate.boot.model.naming.CamelCaseToUnderscoresNamingStrategy",
                "hibernate.generate_statistics", "true",
                "hibernate.cache.use_second_level_cache", "false",
                "hibernate.cache.use_query_cache", "false",
                "hibernate.default_batch_fetch_size", "0",
                "hibernate.session.events.log", "false"
            ));
            return factory;
        }
    }

    @Autowired EntityManagerFactory emf;
    @Autowired HikariDataSource ds;

    void seed() {
        JdbcTemplate sql = new JdbcTemplate(ds);
        sql.execute("CREATE TABLE fixture_digits (d INT PRIMARY KEY)");
        sql.execute("INSERT INTO fixture_digits VALUES (0),(1),(2),(3),(4),(5),(6),(7),(8),(9)");
        sql.execute("CREATE TABLE fixture_numbers (n INT PRIMARY KEY)");
        sql.execute("""
            INSERT INTO fixture_numbers
            SELECT 1 + a.d + 10*b.d + 100*c.d + 1000*d.d + 10000*e.d
            FROM fixture_digits a CROSS JOIN fixture_digits b CROSS JOIN fixture_digits c
            CROSS JOIN fixture_digits d CROSS JOIN fixture_digits e
            WHERE a.d + 10*b.d + 100*c.d + 1000*d.d + 10000*e.d < 75001
            """);
        sql.execute("""
            INSERT INTO users (id,email,password,name,status,role,is_deleted,password_reset_required)
            SELECT n, CONCAT('fixture-',n,'@example.invalid'), 'fixture-not-a-login',
                   CONCAT('fixture-',n),'ACTIVE','USER',false,false FROM fixture_numbers
            """);
        sql.execute("UPDATE users SET role='APPRAISER' WHERE id=75001");
        sql.execute("""
            INSERT INTO items (id,seller_id,name,hope_price,description,image,is_deleted)
            SELECT n,n,CONCAT('item-',n),10000,'fixture','fixture',false
            FROM fixture_numbers WHERE n<=50000
            """);
        sql.execute("""
            INSERT INTO appraises (id,admin_id,item_id,appraise_status,bid_price,is_selected,is_deleted,created_at)
            SELECT n,75001,n,IF(MOD(n,2)=0,'AUCTION','IMMEDIATE_SELL'),10000,true,false,
                   TIMESTAMPADD(SECOND,n,'2026-01-01 00:00:00')
            FROM fixture_numbers WHERE n<=50000
            """);
        sql.execute("""
            INSERT INTO auctions (id,appraise_id,buyer_id,bid_price,status,end_time,is_deleted,settlement_status)
            SELECT n,n,50000+(n DIV 2),10000,'SUCCESSFUL_BID',
                   '2026-02-01 00:00:00',false,'COMPLETED'
            FROM fixture_numbers WHERE n<=50000 AND MOD(n,2)=0
            """);
        sql.execute("""
            INSERT INTO deals (id,auction_id,appraise_id,status,deal_price,created_at)
            SELECT n,IF(MOD(n,2)=0,n,NULL),n,'SOLD',10000,
                   TIMESTAMPADD(SECOND,n,'2026-01-01 00:00:00')
            FROM fixture_numbers WHERE n<=50000
            """);
        assertEquals(COUNT, sql.queryForObject("SELECT COUNT(*) FROM deals", Integer.class));
        assertEquals(COUNT / 2, sql.queryForObject("SELECT COUNT(*) FROM deals WHERE auction_id IS NULL", Integer.class));
        sql.execute("DROP TABLE fixture_numbers");
        sql.execute("DROP TABLE fixture_digits");
        System.out.println("QUERY_FIXTURE deals=50000 auction=25000 immediateNoBuyer=25000 users=75001 pageSize=100");
    }

    private record Sample(double seconds, long queries, long total, List<List<Object>> rows) {}
    private record Pair(Sample baseline, Sample optimized) {}

    private Sample measure(int page, boolean optimized) {
        var stats = emf.unwrap(SessionFactory.class).getStatistics();
        var em = emf.createEntityManager();
        try {
            em.getTransaction().begin();
            stats.clear();
            long start = System.nanoTime();
            Page<DealGetAllQueryResponse> result;
            if (optimized) {
                result = new DealCustomRepositoryImpl(new JPAQueryFactory(em)).findAllDeals(PageRequest.of(page,SIZE));
            } else {
                var deals = em.createQuery("SELECT d FROM Deal d ORDER BY d.createdAt DESC", Deal.class)
                    .setFirstResult(page * SIZE).setMaxResults(SIZE).getResultList();
                var values = deals.stream().map(d -> {
                    var a = d.getAppraise();
                    var auction = d.getAuction();
                    var item = a.getItem();
                    var seller = item.getSeller();
                    var buyer = auction == null ? null : auction.getBuyer();
                    return new DealGetAllQueryResponse(d.getId(),d.getDealPrice(),d.getStatus(),d.getCreatedAt(),
                        a.getAppraiseStatus(),auction == null ? null : auction.getStatus(),
                        item.getId(),item.getName(),seller.getId(),seller.getName(),
                        buyer == null ? null : buyer.getId(),buyer == null ? null : buyer.getName());
                }).toList();
                long total = em.createQuery("SELECT COUNT(d) FROM Deal d", Long.class).getSingleResult();
                result = new PageImpl<>(values, PageRequest.of(page,SIZE), total);
            }
            List<List<Object>> rows = result.getContent().stream().map(d -> Arrays.<Object>asList(
                d.getDealId(),d.getDealPrice(),d.getDealStatus(),d.getCreatedAt(),d.getAppraiseStatus(),
                d.getAuctionStatus(),d.getItemId(),d.getItemTitle(),d.getSellerId(),d.getSellerName(),d.getBuyerId(),d.getBuyerName()
            )).toList();
            em.getTransaction().commit();
            double seconds = (System.nanoTime()-start)/1_000_000_000.0;
            return new Sample(seconds,stats.getPrepareStatementCount(),result.getTotalElements(),rows);
        } finally {
            if(em.getTransaction().isActive()) em.getTransaction().rollback();
            em.close();
        }
    }

    private Pair pair(int page, boolean optimizedFirst) {
        Sample a,b;
        if(optimizedFirst) { b=measure(page,true); a=measure(page,false); }
        else { a=measure(page,false); b=measure(page,true); }
        assertEquals(COUNT,a.total);
        assertEquals(COUNT,b.total);
        assertEquals(SIZE,a.rows.size());
        assertEquals(a.rows,b.rows,"All 12 response fields including nullable buyer must match");
        assertEquals(50L,b.rows.stream().filter(row -> row.get(10)==null).count());
        assertEquals((long)(COUNT-page*SIZE),b.rows.get(0).get(0));
        assertEquals(2L,b.queries,"One page SELECT and one COUNT");
        assertTrue(a.queries>b.queries);
        return new Pair(a,b);
    }

    @Test void compareExistingQueryWithPerRowLazyBaseline() {
        seed();
        for (int p:PAGES) for(int i=0;i<WARMUP;i++) pair(p,i%2!=0);
        List<Sample> before=new ArrayList<>(),after=new ArrayList<>();
        for(int p:PAGES) {
            for(int i=0;i<REPEATS;i++) {
                var pair=pair(p,(i+p)%2!=0);
                before.add(pair.baseline); after.add(pair.optimized);
                System.out.printf(Locale.ROOT,
                    "QUERY_SAMPLE page=%d repeat=%d baselineSeconds=%.6f optimizedSeconds=%.6f baselineSql=%d optimizedSql=%d rows=%d nullBuyer=%d equal=true%n",
                    p,i+1,pair.baseline.seconds,pair.optimized.seconds,pair.baseline.queries,pair.optimized.queries,
                    pair.optimized.rows.size(),pair.optimized.rows.stream().filter(r->r.get(10)==null).count());
            }
        }
        System.out.printf(Locale.ROOT,
            "QUERY_RESULT count=%d size=%d pages=0,249,499 warmupPerPage=%d repeatsPerPage=%d samples=%d baselineMeanSeconds=%.6f optimizedMeanSeconds=%.6f baselineSqlMin=%d baselineSqlMax=%d optimizedSqlMin=%d optimizedSqlMax=%d matchedRows=%d nullableBuyerRows=%d mismatches=0%n",
            COUNT,SIZE,WARMUP,REPEATS,before.size(),mean(before),mean(after),
            minSql(before),maxSql(before),minSql(after),maxSql(after),
            after.stream().mapToInt(s->s.rows.size()).sum(),
            after.stream().flatMap(s->s.rows.stream()).filter(r->r.get(10)==null).count());
    }

    static double mean(List<Sample> samples) { return samples.stream().mapToDouble(Sample::seconds).average().orElseThrow(); }
    static long minSql(List<Sample> samples) { return samples.stream().mapToLong(Sample::queries).min().orElseThrow(); }
    static long maxSql(List<Sample> samples) { return samples.stream().mapToLong(Sample::queries).max().orElseThrow(); }
}
