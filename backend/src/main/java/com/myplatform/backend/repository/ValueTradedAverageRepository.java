package com.myplatform.backend.repository;

import com.myplatform.backend.entity.ValueTradedAverage;
import org.springframework.data.jpa.repository.JpaRepository;

import java.time.LocalDate;
import java.util.List;

/** 저평가 순위 종목의 지난 날 '하루 거래' — {@code ValueTradedHistory} 만 쓴다. */
public interface ValueTradedAverageRepository extends JpaRepository<ValueTradedAverage, Long> {

    List<ValueTradedAverage> findByBasisDateBetween(LocalDate from, LocalDate to);
}
