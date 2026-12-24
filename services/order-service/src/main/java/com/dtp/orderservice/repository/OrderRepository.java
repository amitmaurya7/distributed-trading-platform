package com.dtp.orderservice.repository;

import com.dtp.orderservice.entity.Order;
import com.dtp.orderservice.enums.OrderStatus;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.transaction.annotation.Transactional;

import java.util.Optional;

public interface OrderRepository extends JpaRepository<Order, Long> {
    @Transactional(readOnly = true)
    Optional<Order> findByIdAndOwnerId(long id, long ownerId);

    @Query("""
            select o from Order o where o.ownerId = :ownerId and (:status is null or o.status = :status)
            order by o.createdAt desc, o.id desc
            """)
    Page<Order> history(long ownerId, OrderStatus status, Pageable page);
}
