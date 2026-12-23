package ru.trafficmarkering.repository;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;
import ru.trafficmarkering.model.User;

import ru.trafficmarkering.model.Role;

import java.util.List;
import java.util.Optional;

@Repository
public interface UserRepository extends JpaRepository<User, Long> {
    Optional<User> findByUsername(String username);

    // Сериализуем повторную регистрацию с подтверждением этого же email.
    // Остальные чтения профиля, включая проверку JWT, не захватывают блокировку.
    @org.springframework.data.jpa.repository.Lock(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
    @org.springframework.data.jpa.repository.Query("select u from User u where u.username = ?1")
    Optional<User> findForRegistration(String username);

    @org.springframework.data.jpa.repository.Lock(jakarta.persistence.LockModeType.PESSIMISTIC_READ)
    @org.springframework.data.jpa.repository.Query("select u from User u where u.id = ?1")
    Optional<User> findForHandoff(Long id);

    boolean existsByUsername(String username);

    List<User> findAllByRole(Role role);

    List<User> findAllByOrderByCreatedAtDesc();

    List<User> findAllByReferredByIdAndVerifiedAtIsNotNullOrderByCreatedAtDesc(Long partnerId);
}
