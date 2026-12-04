package com.chartering.repository;

import com.chartering.model.TradeArea;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface TradeAreaRepository extends JpaRepository<TradeArea, Long> {

    /** Dropdown order: the ranges grouped as the market quotes them, ties broken by name. */
    List<TradeArea> findAllByOrderBySortOrderAscNameAsc();
}
