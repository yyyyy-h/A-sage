package com.notesagent.study;

import com.notesagent.tenant.TenantAwareJdbc;
import java.util.UUID;
import org.springframework.stereotype.Repository;

/** 历史讲解只读查询，供归档笔记使用。 */
@Repository
public class StepRepository {

    private final TenantAwareJdbc tenantJdbc;

    public StepRepository(TenantAwareJdbc tenantJdbc) {
        this.tenantJdbc = tenantJdbc;
    }

    /** 该目标术语最近一次讲解原文（生成笔记草稿用）。 */
    public java.util.Optional<String> latestExplanation(UUID ownerId, UUID objectiveTermId) {
        return tenantJdbc.inTenant(ownerId, jdbc -> jdbc.query(
                        "select explanation_text from app.session_steps "
                                + "where owner_id = ? and objective_term_id = ? "
                                + "order by opened_at desc limit 1",
                        (rs, n) -> rs.getString("explanation_text"),
                        ownerId, objectiveTermId)
                .stream().findFirst());
    }
}
