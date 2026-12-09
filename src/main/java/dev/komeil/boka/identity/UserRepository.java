package dev.komeil.boka.identity;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface UserRepository extends JpaRepository<AppUser, UUID> {
  Optional<AppUser> findByUsername(String username);

  @Query(
      value = "SELECT * FROM users WHERE username = :username FOR NO KEY UPDATE",
      nativeQuery = true)
  Optional<AppUser> lockByUsername(@Param("username") String username);

  @Query(
      value =
          """
      SELECT u.* FROM users u JOIN external_identities e ON e.user_id = u.id
      WHERE e.issuer = :issuer AND e.subject = :subject
      """,
      nativeQuery = true)
  Optional<AppUser> findByExternalIdentity(
      @Param("issuer") String issuer, @Param("subject") String subject);

  @Modifying
  @Query(
      value =
          """
          INSERT INTO users (id, username, password_hash, role, enabled, created_at)
          VALUES (gen_random_uuid(), :username, :passwordHash, :role, true, :createdAt)
          ON CONFLICT (username) DO NOTHING
          """,
      nativeQuery = true)
  void insertIfUsernameMissing(
      @Param("username") String username,
      @Param("passwordHash") String passwordHash,
      @Param("role") String role,
      @Param("createdAt") Instant createdAt);
}
