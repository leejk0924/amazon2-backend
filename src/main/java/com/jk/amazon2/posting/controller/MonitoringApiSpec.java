package com.jk.amazon2.posting.controller;

import com.jk.amazon2.posting.dto.BatchCollectionTimeResponse;
import com.jk.amazon2.posting.dto.BatchStatusResponse;
import com.jk.amazon2.posting.dto.CrawlStatusResponse;
import com.jk.amazon2.posting.dto.ErrorLogDto;
import com.jk.amazon2.posting.dto.MonthlyRankingResponse;
import com.jk.amazon2.posting.dto.StatisticsResponse;
import com.jk.amazon2.posting.dto.WeeklyStatisticsResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.http.ResponseEntity;

import java.time.LocalDate;
import java.util.Map;

@Tag(name = "모니터링", description = "배치 모니터링 및 통계 API")
public interface MonitoringApiSpec {

    @Operation(summary = "배치 실행 상태 조회", description = "가장 최근 배치 실행 결과를 반환합니다.")
    @ApiResponse(responseCode = "200", description = "조회 성공")
    ResponseEntity<BatchStatusResponse> getBatchStatus();

    @Operation(summary = "주차별 배치 수집 시간 조회", description = "해당 주차의 배치 수집 시작/종료 시각을 반환합니다.")
    @ApiResponse(responseCode = "200", description = "조회 성공")
    @ApiResponse(responseCode = "400", description = "주 시작일이 월요일이 아님")
    @ApiResponse(responseCode = "404", description = "해당 주차의 배치 실행 기록 없음")
    ResponseEntity<BatchCollectionTimeResponse> getBatchCollectionTime(
            @Parameter(description = "주 시작일 (yyyy-MM-dd, 월요일)") LocalDate weekStartDate
    );

    @Operation(summary = "수집 상태 조회", description = "진행 중인 실행을 뺀 가장 최근 배치 실행으로 수집 상태(GREEN/YELLOW/RED)와 마지막 수집 시각을, 이번 주 배치가 수집한 주(지난주)의 포스팅 수를 반환합니다. RED는 가장 최근 실행이 실패한 경우, YELLOW는 완료된 실행이 없거나 마지막 완료가 8일보다 오래된 경우입니다.")
    @ApiResponse(responseCode = "200", description = "조회 성공")
    ResponseEntity<CrawlStatusResponse> getCrawlStatus();

    @Operation(summary = "스크래핑 에러 목록 조회", description = "재시도 가능한 에러 목록을 페이징 조회합니다.")
    @ApiResponse(responseCode = "200", description = "조회 성공")
    ResponseEntity<Page<ErrorLogDto>> getErrors(Pageable pageable);

    @Operation(summary = "데드레터 목록 조회", description = "3회 재시도 후 실패한 항목 목록을 페이징 조회합니다.")
    @ApiResponse(responseCode = "200", description = "조회 성공")
    ResponseEntity<Page<ErrorLogDto>> getDeadLetters(Pageable pageable);

    @Operation(summary = "에러 재시도", description = "특정 에러 항목을 즉시 재시도합니다.")
    @ApiResponse(responseCode = "200", description = "재시도 요청 성공")
    @ApiResponse(responseCode = "404", description = "에러 항목 없음")
    ResponseEntity<Map<String, String>> retryError(
            @Parameter(description = "에러 ID") Long errorId
    );

    @Operation(summary = "데드레터 재시도", description = "특정 데드레터 항목을 즉시 재시도합니다.")
    @ApiResponse(responseCode = "200", description = "재시도 요청 성공")
    @ApiResponse(responseCode = "404", description = "데드레터 항목 없음")
    ResponseEntity<Map<String, String>> retryDeadLetter(
            @Parameter(description = "데드레터 ID") Long deadLetterId
    );

    @Operation(summary = "포스팅 통계 조회", description = "기간별 멤버별 포스팅 수를 집계합니다.")
    @ApiResponse(responseCode = "200", description = "조회 성공")
    ResponseEntity<StatisticsResponse> getStatistics(
            @Parameter(description = "시작일 (yyyy-MM-dd)") LocalDate startDate,
            @Parameter(description = "종료일 (yyyy-MM-dd)") LocalDate endDate
    );

    @Operation(summary = "주간 통계 조회", description = "특정 주의 총 포스팅 수, 총 인원, 활동 인원, 1인 평균 포스팅 수를 반환합니다.")
    @ApiResponse(responseCode = "200", description = "조회 성공")
    ResponseEntity<WeeklyStatisticsResponse> getWeeklyStatistics(
            @Parameter(description = "주 시작일 (yyyy-MM-dd, 월요일)") LocalDate weekStartDate
    );

    @Operation(summary = "월별 포스팅 랭킹 조회", description = "탈퇴하지 않은 회원 중 해당 월 포스팅 수 상위 10명을 반환합니다.")
    @ApiResponse(responseCode = "200", description = "조회 성공")
    ResponseEntity<MonthlyRankingResponse> getMonthlyRanking(
            @Parameter(description = "연월의 1일 (yyyy-MM-01)") LocalDate yearMonth
    );
}
