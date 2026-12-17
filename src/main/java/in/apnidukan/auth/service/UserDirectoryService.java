package in.apnidukan.auth.service;

import in.apnidukan.auth.domain.User;
import in.apnidukan.common.context.TeamRole;
import in.apnidukan.auth.repo.UserRepository;
import in.apnidukan.common.context.UserDirectory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/** People, for other modules (see {@link UserDirectory}). */
@Service
public class UserDirectoryService implements UserDirectory {

    private final UserRepository users;
    private final org.springframework.jdbc.core.JdbcTemplate jdbc;

    /** The Play review number as set (PLAY_REVIEW_PHONE; normalised, null when off): see PlayReviewNumber. */
    private final String reviewPhone;

    public UserDirectoryService(UserRepository users, org.springframework.jdbc.core.JdbcTemplate jdbc,
                                @org.springframework.beans.factory.annotation.Value(
                                        "${app.auth.play-review.phone:}") String reviewPhoneSetting) {
        this.reviewPhone = reviewPhone(reviewPhoneSetting);
        this.users = users;
        this.jdbc = jdbc;
    }

    /** PlayReviewNumber stops the server for a number that isn't a mobile number: null here then. */
    private static String reviewPhone(String setting) {
        String p = setting == null ? "" : setting.strip();
        if (p.isEmpty()) {
            return null;
        }
        try {
            return PhoneNumbers.normalize(p);
        } catch (in.apnidukan.common.error.ApiException e) {
            return null;
        }
    }

    @Override
    @Transactional(readOnly = true)
    public boolean testOrReviewPhone(String phone) {
        if (phone == null) {
            return false;
        }
        if (phone.equals(reviewPhone)) {
            return true;
        }
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM test_phones WHERE phone = ?) "
                + "OR EXISTS (SELECT 1 FROM users WHERE phone = ? AND test_account AND deleted_at IS NULL)",
                Boolean.class, phone, phone));
    }

    @Override
    @Transactional(readOnly = true)
    public boolean isTestAccount(UUID userId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM users WHERE id = ? "
                + "AND test_account)", Boolean.class, userId));
    }

    /** One statement for the whole batch (the primary key, by an array): a message to lakhs of people is one read. */
    @Override
    @Transactional(readOnly = true)
    public Map<UUID, String> languages(Collection<UUID> userIds) {
        Map<UUID, String> out = new java.util.HashMap<>();
        if (userIds.isEmpty()) {
            return out;
        }
        Object[] ids = userIds.stream().distinct().toArray();
        jdbc.query("SELECT id, language FROM users WHERE id = ANY (?) AND language IS NOT NULL",
                ps -> ps.setArray(1, ps.getConnection().createArrayOf("uuid", ids)),
                rs -> {
                    out.put(rs.getObject("id", UUID.class), rs.getString("language"));
                });
        return out;
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<UUID> findByPhone(String phoneInput) {
        return users.findByPhone(PhoneNumbers.normalize(phoneInput)).map(User::getId);
    }

    @Override
    public String normalizePhone(String phoneInput) {
        return PhoneNumbers.normalize(phoneInput);
    }

    @Override
    @Transactional(readOnly = true)
    public Map<UUID, Person> find(Collection<UUID> userIds) {
        return users.findAllById(userIds).stream()
                .map(u -> new Person(u.getId(), u.getName(), u.getPhone()))
                .collect(Collectors.toMap(Person::id, Function.identity()));
    }

    @Override
    @Transactional(readOnly = true)
    public boolean isActive(UUID userId) {
        return users.findById(userId).filter(u -> !u.isDeleted()).isPresent();
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean lockIfActive(UUID userId) {
        return users.lockIfActive(userId).orElse(false);
    }

    @Override
    @Transactional(readOnly = true)
    public List<String> missingProfile(UUID userId) {
        User u = users.findById(userId).orElse(null);
        if (u == null) {
            return List.of("email", "name");
        }
        List<String> missing = new java.util.ArrayList<>();
        if (!u.isEmailVerified()) {
            missing.add("email");
        }
        if (u.getName() == null || u.getName().isBlank()) {
            missing.add("name");
        }
        return List.copyOf(missing);
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<UUID> findByVerifiedEmail(String email) {
        if (email == null || email.isBlank()) {
            return Optional.empty();
        }
        return users.findIdByVerifiedEmail(email.strip()).filter(this::isActive);
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<String> verifiedEmail(UUID userId) {
        return users.findById(userId).filter(u -> !u.isDeleted()).filter(User::isEmailVerified).map(User::getEmail);
    }

    @Override
    @Transactional(readOnly = true)
    public List<UUID> supportStaff() {
        return users.findSupportStaff();
    }

    @Override
    @Transactional(readOnly = true)
    public boolean isAdmin(UUID userId) {
        return users.findById(userId).map(User::isAdmin).orElse(false);
    }

    @Override
    @Transactional(readOnly = true)
    public TeamRole teamRole(UUID userId) {
        // Read fresh from the row (never an entity cached earlier in this transaction): assignments check the role
        // again after waiting for the team lock
        return users.findTeamRoleById(userId).map(r -> switch (r) {
            case "SUPER_ADMIN" -> TeamRole.SUPER_ADMIN;
            case "ADMIN:FIELD_AGENT" -> TeamRole.FIELD_AGENT;
            case "ADMIN:SUPPORT" -> TeamRole.SUPPORT;
            default -> TeamRole.NONE;
        }).orElse(TeamRole.NONE);
    }
}
