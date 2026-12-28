package ru.trafficmarkering.it;

import org.junit.jupiter.api.Test;
import ru.trafficmarkering.model.Role;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class ReferralRegistrationBusinessTest extends BusinessTest {

    @Test
    void eitherInviterCanRegisterBothRolesAndVerifiedUsersCannotBeReassigned() {
        String creatorCode = activate(creator());
        String customerCode = activate(customer());
        assertThat(creatorCode).isNotBlank().isNotEqualTo(customerCode);
        assertThat(customerCode).isNotBlank();
        for (String code : new String[]{creatorCode, customerCode}) {
            String alternative = code.equals(creatorCode) ? customerCode : creatorCode;
            for (Role role : Role.selfRegistrable()) {
                String email = uniqueEmail("invitee");
                register(email, "Участник", role, code);
                postAs(null, Map.of("name", "Участник", "email", email, "role", role.name(), "referralCode", alternative),
                        "/api/auth/register").andExpect(status().isConflict());
                String linked = jdbc.queryForObject("""
                        SELECT p.code FROM users u JOIN partner p ON p.id = u.referred_by
                        WHERE u.username = ? AND u.verified_at IS NOT NULL
                        """, String.class, email);
                assertThat(linked).isEqualTo(code);
            }
        }
    }

    private String activate(String token) {
        return postAs(token, null, "/api/partner").andExpect(status().isOk()).json().get("code").asText();
    }
}
