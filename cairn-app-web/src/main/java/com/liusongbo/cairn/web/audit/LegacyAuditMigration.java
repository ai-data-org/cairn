package com.liusongbo.cairn.web.audit;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.liusongbo.cairn.web.util.CairnDatabase;
import com.liusongbo.cairn.web.entity.CairnAudit;
import com.liusongbo.cairn.web.mapper.CairnAuditMapper;
import org.apache.ibatis.session.SqlSessionFactory;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import com.liusongbo.cairn.web.http.Result;

/**
 * 把旧版独立审计库里的 {@code cairn_audit} 数据迁入合一后的 Cairn 库（ADR-0035）。
 *
 * <p>读写都走 MyBatis-Plus 的 {@link CairnAuditMapper}：源库用临时
 * {@code UnpooledDataSource} + 独立的 SqlSessionFactory，目标库用传入的数据源。
 * 按 {@code trace_id} 去重，可重复执行；只读源库，不删不改。
 */
public final class LegacyAuditMigration {

    private static final org.slf4j.Logger log =
            org.slf4j.LoggerFactory.getLogger(LegacyAuditMigration.class);

    private LegacyAuditMigration() {
    }

    /** 迁移结果。 */
    public record Result(int scanned, int inserted, int skipped) {
    }

    /**
     * 从源库复制到目标库。
     *
     * @param target 目标（Cairn 统一库）的 DataSource
     */
    public static Result migrate(DataSource target,
                                 String sourceUrl, String sourceUser, String sourcePassword) {
        if (sourceUrl == null || sourceUrl.isBlank()) {
            throw new IllegalArgumentException("旧审计库 URL 不能为空");
        }
        // 源库是外部旧库：用 Spring 的 DriverManagerDataSource（JDBC URL 自带驱动类型，
        // 无需单独类名；UnpooledDataSource 需要 driverClassName 或线程上下文驱动，靠不住）。
        var sourceDs = new org.springframework.jdbc.datasource.DriverManagerDataSource(
                sourceUrl,
                sourceUser == null ? "" : sourceUser,
                sourcePassword == null ? "" : sourcePassword);
        SqlSessionFactory sourceFactory = CairnDatabase.sessionFactory(sourceDs);
        SqlSessionFactory targetFactory = CairnDatabase.sessionFactory(target);
        SqlSessionTemplate sourceTemplate = new SqlSessionTemplate(sourceFactory);
        SqlSessionTemplate targetTemplate = new SqlSessionTemplate(targetFactory);
        TransactionTemplate tx = CairnDatabase.transactionTemplate(target);

        CairnAuditMapper source = sourceTemplate.getMapper(CairnAuditMapper.class);
        CairnAuditMapper dst = targetTemplate.getMapper(CairnAuditMapper.class);

        List<CairnAudit> rows = source.selectList(new LambdaQueryWrapper<>());
        AtomicInteger scanned = new AtomicInteger();
        AtomicInteger inserted = new AtomicInteger();
        AtomicInteger skipped = new AtomicInteger();
        final int batch = 500;
        for (int start = 0; start < rows.size(); start += batch) {
            int end = Math.min(start + batch, rows.size());
            List<CairnAudit> chunk = rows.subList(start, end);
            tx.executeWithoutResult(status -> {
                for (CairnAudit row : chunk) {
                    scanned.incrementAndGet();
                    if (dst.selectById(row.getTraceId()) != null) {
                        skipped.incrementAndGet();
                        continue;
                    }
                    dst.insert(row);
                    inserted.incrementAndGet();
                }
            });
        }
        log.info("旧审计数据迁移完成：扫描 {} 条，迁入 {} 条，已存在跳过 {} 条",
                scanned.get(), inserted.get(), skipped.get());
        return new Result(scanned.get(), inserted.get(), skipped.get());
    }
}
