package com.ledgerly.security;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

/**
 * Persistence access for {@code users}.
 */
@Repository
public class UserRepository {

    private static final RowMapper<UserAccount> USER_ROW_MAPPER = (rs, rowNum) -> new UserAccount(
        rs.getLong("id"),
        rs.getString("username"),
        rs.getString("client_id"),
        rs.getString("password_hash"),
        UserRole.valueOf(rs.getString("role")),
        rs.getBoolean("enabled")
    );

    private static final RowMapper<ClientUserSummary> CLIENT_SUMMARY_ROW_MAPPER = (rs, rowNum) ->
        new ClientUserSummary(
            rs.getLong("id"),
            rs.getString("username"),
            rs.getString("client_id"),
            rs.getBoolean("enabled")
        );

    private final JdbcTemplate jdbcTemplate;

    public UserRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public Optional<UserAccount> findByUsername(String username) {
        List<UserAccount> rows = jdbcTemplate.query(
            """
            SELECT id, username, client_id, password_hash, role, enabled
              FROM users
             WHERE username = ?
            """,
            USER_ROW_MAPPER,
            username
        );
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.getFirst());
    }

    public UserAccount upsertUser(String username, String clientId, String passwordHash, UserRole role) {
        UserAccount saved = jdbcTemplate.queryForObject(
            """
            INSERT INTO users (username, client_id, password_hash, role, enabled)
            VALUES (?, ?, ?, ?, TRUE)
            ON CONFLICT (username) DO UPDATE
               SET client_id = EXCLUDED.client_id,
                   password_hash = EXCLUDED.password_hash,
                   role = EXCLUDED.role,
                   enabled = TRUE,
                   updated_at = now()
            RETURNING id, username, client_id, password_hash, role, enabled
            """,
            USER_ROW_MAPPER,
            username,
            clientId,
            passwordHash,
            role.name()
        );
        if (saved == null) {
            throw new IllegalStateException("Failed to upsert user " + username);
        }
        return saved;
    }

    public boolean existsEnabledClientByClientId(String clientId) {
        Integer count = jdbcTemplate.queryForObject(
            """
            SELECT COUNT(*)
              FROM users
             WHERE client_id = ?
               AND role = 'CLIENT'
               AND enabled = TRUE
            """,
            Integer.class,
            clientId
        );
        return count != null && count > 0;
    }

    public List<ClientUserSummary> listEnabledClientUsers() {
        return jdbcTemplate.query(
            """
            SELECT id, username, client_id, enabled
              FROM users
             WHERE role = 'CLIENT'
               AND enabled = TRUE
             ORDER BY client_id ASC, id ASC
            """,
            CLIENT_SUMMARY_ROW_MAPPER
        );
    }
}
