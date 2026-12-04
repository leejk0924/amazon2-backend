package com.jk.amazon2.member.integration;

import com.jk.amazon2.common.exception.RestApiException;
import com.jk.amazon2.member.exception.MemberErrorCode;
import com.jk.amazon2.member.repository.MemberRepository;
import com.jk.amazon2.member.service.MemberService;
import com.jk.amazon2.testsupport.CategoryMother;
import com.jk.amazon2.testsupport.IntegrationTestSupport;
import com.jk.amazon2.testsupport.MemberMother;
import io.restassured.module.mockmvc.RestAssuredMockMvc;
import io.restassured.module.mockmvc.response.MockMvcResponse;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.mysql.MySQLContainer;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@TestPropertySource(properties = "spring.jpa.hibernate.ddl-auto=none")
@Import(MemberHardDeleteIntegrationTest.FlywaySchemaConfig.class)
@ExtendWith(OutputCaptureExtension.class)
@DisplayName("[통합] 회원 영구 삭제 - 운영 스키마(Flyway) 기준")
class MemberHardDeleteIntegrationTest extends IntegrationTestSupport {

    private static final List<String> MEMBER_OWNED_TABLES = List.of(
            "posting",
            "posting_error",
            "posting_dead_letter",
            "monthly_posting_summary"
    );
    private static final String CATEGORY_CODE = "DEV";
    private static final String PURGE_LOG_PREFIX = "[MEMBER] 회원 영구 삭제 완료 - memberId=";

    @TestConfiguration(proxyBeanMethods = false)
    static class FlywaySchemaConfig {
        @Bean(initMethod = "migrate")
        Flyway flyway(DataSource dataSource) {
            return Flyway.configure()
                    .dataSource(dataSource)
                    .locations("classpath:/db/migration")
                    .load();
        }
    }

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private JdbcTemplate jdbcTemplate;
    @Autowired
    private MemberService memberService;
    @Autowired
    private MemberRepository memberRepository;
    @Autowired
    private TransactionTemplate transactionTemplate;
    @Autowired
    private MySQLContainer mySQLContainer;

    @BeforeEach
    void setUp() {
        RestAssuredMockMvc.mockMvc(mockMvc);
        jdbcTemplate.update(CategoryMother.INSERT_SQL, CategoryMother.defaultParams(CATEGORY_CODE, "개발"));
    }

    @DisplayName("[통합] DELETE /members/{nickname}/permanent - 연관 데이터가 있어도 회원과 연관 데이터가 함께 삭제된다 [204 No Content]")
    @Test
    void hardDelete_withOwnedData_deletesMemberAndOwnedData(CapturedOutput output) {
        // given
        Long targetId = insertMemberWithOwnedData("hard_delete_target", true);
        Long otherId = insertMemberWithOwnedData("other_member", false);

        // when
        MockMvcResponse response = RestAssuredMockMvc
                .given()
                .when()
                .delete("/members/{nickname}/permanent", "hard_delete_target");

        // then
        assertThat(response.statusCode()).isEqualTo(HttpStatus.NO_CONTENT.value());
        assertThat(output.getAll().lines().filter(line -> line.contains(PURGE_LOG_PREFIX + targetId)))
                .as("대상 회원 파기 완료 로그")
                .hasSize(1);
        assertThat(countMember(targetId)).isZero();
        MEMBER_OWNED_TABLES.forEach(table ->
                assertThat(countOwnedRows(table, targetId)).as("%s 의 대상 회원 데이터 삭제", table).isZero());

        assertThat(countMember(otherId)).isEqualTo(1);
        MEMBER_OWNED_TABLES.forEach(table ->
                assertThat(countOwnedRows(table, otherId)).as("%s 의 다른 회원 데이터 유지", table).isEqualTo(1));
    }

    @DisplayName("[통합] 영구 삭제 트랜잭션이 롤백되면 회원과 연관 데이터가 남고 파기 완료 로그도 남지 않는다 [rollback]")
    @Test
    void hardDelete_rolledBack_keepsDataAndWritesNoPurgeLog(CapturedOutput output) {
        // given
        Long targetId = insertMemberWithOwnedData("hard_delete_target", true);

        // when
        transactionTemplate.executeWithoutResult(status -> {
            memberService.hardDelete("hard_delete_target");
            status.setRollbackOnly();
        });

        // then
        assertThat(output).doesNotContain(PURGE_LOG_PREFIX + targetId);
        assertThat(countMember(targetId)).isEqualTo(1);
        MEMBER_OWNED_TABLES.forEach(table ->
                assertThat(countOwnedRows(table, targetId)).as("%s 의 대상 회원 데이터 유지", table).isEqualTo(1));
    }

    @DisplayName("[통합] 영구 삭제가 회원 행을 기다리는 동안 복구가 먼저 커밋되면 회원과 연관 데이터가 남고 MEMBER_NOT_DELETED로 거절된다 [concurrency]")
    @Test
    void hardDelete_afterConcurrentRestoreCommitted_keepsActiveMemberAndData(CapturedOutput output) {
        // given
        Long targetId = insertMemberWithOwnedData("hard_delete_target", true);

        // when
        CompletableFuture<Void> hardDelete = transactionTemplate.execute(status -> {
            memberService.restore("hard_delete_target");
            memberRepository.flush();
            CompletableFuture<Void> pending = CompletableFuture.runAsync(() -> memberService.hardDelete("hard_delete_target"));
            await().atMost(Duration.ofSeconds(10)).until(() -> countRowLockWaitsOnMember() > 0);
            return pending;
        });

        // then
        assertThat(hardDelete).failsWithin(Duration.ofSeconds(10))
                .withThrowableOfType(ExecutionException.class)
                .havingCause()
                .isInstanceOf(RestApiException.class)
                .withMessageContaining(MemberErrorCode.MEMBER_NOT_DELETED.getMessage());
        assertThat(output).doesNotContain(PURGE_LOG_PREFIX + targetId);
        assertThat(jdbcTemplate.queryForObject("SELECT deleted FROM member WHERE id = ?", Boolean.class, targetId)).isFalse();
        MEMBER_OWNED_TABLES.forEach(table ->
                assertThat(countOwnedRows(table, targetId)).as("%s 의 대상 회원 데이터 유지", table).isEqualTo(1));
    }

    @DisplayName("[통합] PATCH /members/{nickname}/restore - 영구 삭제가 회원 행을 잠근 동안 들어온 복구는 영구 삭제 커밋 후 MEMBER_NOT_FOUND로 끝난다 [404 Not Found]")
    @Test
    void restore_whileHardDeleteHoldsLock_respondsNotFoundAfterHardDeleteCommitted() {
        // given
        Long targetId = insertMemberWithOwnedData("hard_delete_target", true);

        // when
        CompletableFuture<MockMvcResponse> restore = transactionTemplate.execute(status -> {
            memberService.hardDelete("hard_delete_target");
            CompletableFuture<MockMvcResponse> pending = CompletableFuture.supplyAsync(() -> RestAssuredMockMvc
                    .given()
                    .when()
                    .patch("/members/{nickname}/restore", "hard_delete_target"));
            await().atMost(Duration.ofSeconds(10)).until(() -> countRowLockWaitsOnMember() > 0);
            return pending;
        });

        // then
        assertThat(restore).succeedsWithin(Duration.ofSeconds(10))
                .satisfies(response -> {
                    assertThat(response.statusCode()).isEqualTo(HttpStatus.NOT_FOUND.value());
                    assertThat(response.jsonPath().getString("code")).isEqualTo(MemberErrorCode.MEMBER_NOT_FOUND.name());
                });
        assertThat(countMember(targetId)).isZero();
        MEMBER_OWNED_TABLES.forEach(table ->
                assertThat(countOwnedRows(table, targetId)).as("%s 의 대상 회원 데이터 삭제", table).isZero());
    }

    private Long insertMemberWithOwnedData(String nickname, boolean deleted) {
        Object[] params = deleted
                ? MemberMother.deletedParams(nickname, CATEGORY_CODE)
                : MemberMother.activeParams(nickname, CATEGORY_CODE);
        jdbcTemplate.update(MemberMother.INSERT_SQL, params);
        Long memberId = jdbcTemplate.queryForObject("SELECT id FROM member WHERE nickname = ?", Long.class, nickname);

        LocalDate weekStart = LocalDate.of(2026, 6, 1);
        jdbcTemplate.update("INSERT INTO posting (member_id, week_start_date, created_by) VALUES (?, ?, 'system')",
                memberId, weekStart);
        jdbcTemplate.update("INSERT INTO posting_error (member_id, target_date, day_of_week, error_message) VALUES (?, ?, 'MONDAY', 'error')",
                memberId, weekStart);
        jdbcTemplate.update("INSERT INTO posting_dead_letter (member_id, target_date, day_of_week, error_message) VALUES (?, ?, 'MONDAY', 'error')",
                memberId, weekStart);
        jdbcTemplate.update("INSERT INTO monthly_posting_summary (member_id, summary_month, total_count) VALUES (?, ?, 7)",
                memberId, weekStart);
        return memberId;
    }

    private int countRowLockWaitsOnMember() throws SQLException {
        try (Connection root = DriverManager.getConnection(mySQLContainer.getJdbcUrl(), "root", mySQLContainer.getPassword());
             PreparedStatement statement = root.prepareStatement(
                     "SELECT count(*) FROM performance_schema.data_locks WHERE OBJECT_SCHEMA = ? AND OBJECT_NAME = 'member' AND LOCK_TYPE = 'RECORD' AND LOCK_STATUS = 'WAITING'")) {
            statement.setString(1, mySQLContainer.getDatabaseName());
            try (ResultSet resultSet = statement.executeQuery()) {
                resultSet.next();
                return resultSet.getInt(1);
            }
        }
    }

    private Integer countMember(Long memberId) {
        return jdbcTemplate.queryForObject("SELECT count(*) FROM member WHERE id = ?", Integer.class, memberId);
    }

    private Integer countOwnedRows(String table, Long memberId) {
        return jdbcTemplate.queryForObject("SELECT count(*) FROM " + table + " WHERE member_id = ?", Integer.class, memberId);
    }
}
