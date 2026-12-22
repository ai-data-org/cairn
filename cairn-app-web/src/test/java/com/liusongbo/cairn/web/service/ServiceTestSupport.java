package com.liusongbo.cairn.web.service;

import com.liusongbo.cairn.exec.QueryRunner;
import com.liusongbo.cairn.ontology.Ontology;
import com.liusongbo.cairn.spec.auth.Policies;
import com.liusongbo.cairn.spec.emit.SqlDialect;
import com.liusongbo.cairn.web.audit.AuditSamples;
import com.liusongbo.cairn.web.audit.AuditSink;
import com.liusongbo.cairn.web.config.CairnProperties;
import com.liusongbo.cairn.web.config.TestDb;
import com.liusongbo.cairn.web.mapper.CairnAccessPolicyMapper;
import com.liusongbo.cairn.web.mapper.CairnAuditMapper;
import com.liusongbo.cairn.web.mapper.CairnCommentMapper;
import com.liusongbo.cairn.web.mapper.CairnHealthSnapshotMapper;
import com.liusongbo.cairn.web.mapper.CairnMetricOwnerMapper;
import com.liusongbo.cairn.web.mapper.CairnModelMapper;
import com.liusongbo.cairn.web.mapper.CairnModelReleaseMapper;
import com.liusongbo.cairn.web.mapper.CairnModelVersionMapper;
import com.liusongbo.cairn.web.mapper.CairnPolicyRuleMapper;

import javax.sql.DataSource;

/** 服务测试用最小手工装配：真实 Mapper + 轻量 Runtime，不起 Spring 容器。 */
final class ServiceTestSupport {

    private ServiceTestSupport() {
    }

    record Wiring(
            DataSource ds,
            CairnModelMapper models,
            CairnModelVersionMapper versions,
            CairnModelReleaseMapper releases,
            CairnQueryService query,
            OntologyRuntime ontologyRuntime,
            PolicyRuntime policyRuntime,
            PublishedModels publishedModels,
            BusinessDataSource businessDataSource,
            AuditSamples auditSamples,
            HealthWatch healthWatch
    ) {
        ModelService modelService() {
            return new ModelService(models, versions, releases, ontologyRuntime,
                    publishedModels, businessDataSource, auditSamples, "postgresql");
        }

        OntologyService ontologyService() {
            return new OntologyService(
                    TestDb.mapper(ds, com.liusongbo.cairn.web.mapper.CairnOntologyMapper.class),
                    TestDb.mapper(ds, com.liusongbo.cairn.web.mapper.CairnOntologyVersionMapper.class),
                    ontologyRuntime, publishedModels);
        }

        PolicyService policyService() {
            return new PolicyService(models, versions,
                    TestDb.mapper(ds, CairnAccessPolicyMapper.class),
                    TestDb.mapper(ds, CairnPolicyRuleMapper.class), policyRuntime,
                    publishedModels);
        }

        GovernanceService governanceService() {
            return new GovernanceService(publishedModels,
                    TestDb.mapper(ds, CairnMetricOwnerMapper.class),
                    TestDb.mapper(ds, CairnCommentMapper.class), healthWatch);
        }
    }

    static Wiring wiring(DataSource ds) {
        var models = TestDb.mapper(ds, CairnModelMapper.class);
        var versions = TestDb.mapper(ds, CairnModelVersionMapper.class);
        var releases = TestDb.mapper(ds, CairnModelReleaseMapper.class);
        var provider = new StoreBackedProvider(models, versions);
        var query = new CairnQueryService(provider, Policies.open(), Ontology.empty(),
                null, AuditSink.noop(), SqlDialect.POSTGRESQL);
        var ontologyRuntime = new OntologyRuntime(query, Ontology.empty(), false);
        var policyRuntime = new PolicyRuntime(query, Policies.denyAll(), true);
        var published = new PublishedModels(models, versions, ontologyRuntime);
        var business = new BusinessDataSource("postgresql", new CairnProperties(null, null, null, null, null, null, null, null));
        var auditSamples = new AuditSamples(TestDb.mapper(ds, CairnAuditMapper.class));
        var healthWatch = new HealthWatch(TestDb.mapper(ds, CairnHealthSnapshotMapper.class));
        return new Wiring(ds, models, versions, releases, query, ontologyRuntime,
                policyRuntime, published, business, auditSamples, healthWatch);
    }
}
