package com.jk.amazon2.posting.repository;

import com.jk.amazon2.posting.entity.Posting;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface PostingRepository extends JpaRepository<Posting, Long> {

    @Query("SELECT p FROM Posting p WHERE p.weekStartDate = :startDate")
    Page<Posting> findAllByWeekStartDate(
        @Param("startDate") LocalDate startDate,
        Pageable pageable
    );

    @Query("""
            SELECT p FROM Posting p
            WHERE EXISTS (SELECT m FROM Member m WHERE m.id = p.memberId AND m.deleted = false)
              AND (:startDate IS NULL OR p.weekStartDate >= :startDate)
              AND (:endDate IS NULL OR p.weekStartDate <= :endDate)
              AND (:memberId IS NULL OR p.memberId = :memberId)
            """)
    Page<Posting> findAllBySearchCondition(
        @Param("startDate") LocalDate startDate,
        @Param("endDate") LocalDate endDate,
        @Param("memberId") Long memberId,
        Pageable pageable
    );

    @Query("""
            SELECT p FROM Posting p
            WHERE p.memberId IN :memberIds
              AND p.weekStartDate >= :startDate
              AND p.weekStartDate <= :endDate
            """)
    List<Posting> findAllByMemberIdsAndDateRange(
        @Param("memberIds") Collection<Long> memberIds,
        @Param("startDate") LocalDate startDate,
        @Param("endDate") LocalDate endDate
    );

    @Query("SELECT p FROM Posting p WHERE p.memberId = :memberId AND p.weekStartDate = :weekStartDate")
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<Posting> findByMemberIdAndWeekStartDateWithLock(
        @Param("memberId") Long memberId,
        @Param("weekStartDate") LocalDate weekStartDate
    );

    @Query("SELECT p FROM Posting p WHERE p.weekStartDate = :weekStartDate")
    List<Posting> findAllByWeekStartDate(@Param("weekStartDate") LocalDate weekStartDate);

    @Query("""
            SELECT COALESCE(SUM(
                COALESCE(p.mon,0) + COALESCE(p.tue,0) + COALESCE(p.wed,0) + COALESCE(p.thu,0)
                + COALESCE(p.fri,0) + COALESCE(p.sat,0) + COALESCE(p.sun,0)
            ), 0)
            FROM Posting p
            WHERE p.memberId = :memberId
              AND p.weekStartDate >= :monthStart
              AND p.weekStartDate <= :monthEnd
            """)
    int sumTotalByMemberAndMonth(
        @Param("memberId") Long memberId,
        @Param("monthStart") LocalDate monthStart,
        @Param("monthEnd") LocalDate monthEnd
    );

    @Query("""
            SELECT COALESCE(SUM(
                COALESCE(p.mon,0) + COALESCE(p.tue,0) + COALESCE(p.wed,0) + COALESCE(p.thu,0)
                + COALESCE(p.fri,0) + COALESCE(p.sat,0) + COALESCE(p.sun,0)
            ), 0)
            FROM Posting p
            WHERE p.weekStartDate = :weekStartDate
            """)
    long sumTotalByWeekStartDate(@Param("weekStartDate") LocalDate weekStartDate);

    @Query("SELECT DISTINCT p.weekStartDate FROM Posting p WHERE p.memberId = :memberId")
    List<LocalDate> findDistinctWeekStartDatesByMemberId(@Param("memberId") Long memberId);

    @Modifying
    @Query("DELETE FROM Posting p WHERE p.memberId = :memberId")
    int deleteAllByMemberId(@Param("memberId") Long memberId);
}
