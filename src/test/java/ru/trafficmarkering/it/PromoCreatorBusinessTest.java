package ru.trafficmarkering.it;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import ru.trafficmarkering.model.Role;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class PromoCreatorBusinessTest extends CreatorFlowSupport {
    private static final String ADMIN="/api/admin/promos";
    private static final String PAY="/api/earnings/payouts";
    private static String address() {
        return "0x"+UUID.randomUUID().toString().replace("-","")+"abcd1234";
    }
    private String code(int max) {
        String key="QA"+UUID.randomUUID().toString().substring(0,8).toUpperCase(java.util.Locale.ROOT);
        postAs(superAdmin(),Map.of("code",key,"creators",true,"customers",true,
                "days",10,"capKopecks",500,"maxUsers",max),ADMIN).andExpect(status().isOk());
        return key;
    }
    private Resp activate(Actor creator,String code) {
        return postAs(creator.token(),Map.of("code",code,"fromLink",true),"/api/promos/apply");
    }
    private JsonNode mine(Actor creator) {
        return getAs(creator.token(),"/api/promos/me").andExpect(status().isOk()).json();
    }
    private JsonNode report(String code) {
        return getAs(superAdmin(),ADMIN+"/"+code+"?days=30").andExpect(status().isOk()).json();
    }
    private Resp request(Actor creator,long amount,long fee,String address) {
        return postAs(creator.token(),Map.of("network","BEP20","walletAddress",address,
                "amountKopecks",amount,"expectedTransferKopecks",amount-fee-300),PAY);
    }
    private void earn(Actor creator) {
        Actor customer=fundedCustomer(FUNDS);
        UUID work=submittedApplication(creator,launchCampaign(customer));
        decide(customer,work,"APPROVED",null).andExpect(status().isOk());
        postViews(work,2_000L,null).andExpect(status().isOk());
        ageApprovedWork(work,Duration.ofDays(6));
        postAs(SERVICE_TOKEN,null,"/api/tech/earnings/credit").andExpect(status().isOk());
    }
    private void expire(Actor creator) {
        jdbc.update("update promo_first_access set available_at=now()-interval '240 hours' where user_id=?",creator.id());
    }

    @Test
    void holdsAndWithdrawalReservationsHaveDifferentClocksAndPreserveNet() {
        String code=code(10),address=address();
        Actor actor=newCreator();
        assertThat(activate(actor,code.toLowerCase(java.util.Locale.ROOT)).andExpect(status().isOk()).json()
                .path("state").asText()).isEqualTo("WAITING");
        assertThat(mine(actor).path("startsAt").isNull()).isTrue();
        earn(actor);
        // Не было визита в кошелёк между проводкой и проверкой даты.
        assertThat(longColumn("select count(*) from promo_first_access where user_id=?",actor.id())).isOne();
        JsonNode before=mine(actor);
        assertThat(Duration.between(Instant.parse(before.get("startsAt").asText()),
                Instant.parse(before.get("expiresAt").asText()))).isEqualTo(Duration.ofHours(240));
        postAs(superAdmin(),Map.of("paused",true),ADMIN+"/"+code+"/pause").andExpect(status().isOk());
        activate(newCreator(),code).andExpect(status().isConflict());
        String id=request(actor,2000,0,address).andExpect(status().isCreated()).json().at("/transaction/publicId").asText();
        assertThat(mine(actor).get("remainingKopecks").asLong()).isEqualTo(300);
        request(actor,4000,0,address).andExpect(status().isConflict());
        JsonNode second=request(actor,4000,100,address).andExpect(status().isCreated()).json();
        assertThat(second.at("/transfer/commissionKopecks").asLong()).isEqualTo(100);
        assertThat(mine(actor).get("reservedKopecks").asLong()).isEqualTo(500);
        postAs(actor.token(),null,PAY+"/"+id+"/cancel").andExpect(status().isOk());
        assertThat(mine(actor).path("remainingKopecks").asLong()).isEqualTo(200);
        assertThat(mine(actor).path("startsAt")).isEqualTo(before.path("startsAt"));
        expire(actor);
        assertThat(mine(actor).path("state").asText()).isEqualTo("EXPIRED");
        request(actor,2000,0,address).andExpect(status().isConflict());
        request(actor,2000,200,address).andExpect(status().isCreated());
        JsonNode metrics=report(code).get("creators");
        assertThat(metrics.path("reservedKopecks").asLong()).isEqualTo(300);
        assertThat(metrics.path("returnedKopecks").asLong()).isEqualTo(200);
        assertThat(metrics.path("expiredKopecks").asLong()).isEqualTo(200);
        assertThat(metrics.path("approved").asLong()).isOne();
        assertThat(metrics.path("fromLink").asLong()).isOne();
        assertThat(metrics.path("requested").asLong()).isOne();
    }

    @Test
    void eligibleAndPriorAccountsCannotActivateAndOnlySuperAdminCanManage() {
        Actor old=newCreator();
        String key=code(3);
        activate(old,key).andExpect(status().isConflict());
        Actor late=newCreator();
        earn(late);
        activate(late,key).andExpect(status().isConflict());
        Actor user=newCreator();
        activate(user,key).andExpect(status().isOk());
        activate(user,key).andExpect(status().isConflict());
        Actor admin=newStaff(Role.ADMIN);
        getAs(admin.token(),ADMIN).andExpect(status().isForbidden());
        getAs(user.token(),ADMIN+"/"+key).andExpect(status().isForbidden());
        postAs(admin.token(),Map.of("paused",true),ADMIN+"/"+key+"/pause").andExpect(status().isForbidden());
        assertThat(report(key).at("/creators/ineligible").asInt()).isEqualTo(2);
        assertThat(report(key).at("/creators/duplicates").asInt()).isEqualTo(1);
    }

    @Test
    void sharedDestinationReviewsOnlyTheDiscountBeforeReservingMoney() {
        String key=code(10),address=address();
        Actor one=newCreator(),two=newCreator();
        for (Actor person:List.of(one,two)) {
            activate(person,key).andExpect(status().isOk());
            earn(person);
        }
        request(one,2000,0,address).andExpect(status().isCreated());
        request(two,25000,2000,address).andExpect(status().isConflict());
        assertThat(mine(two).path("state").asText()).isEqualTo("ACTIVE");
        request(two,2000,0,address).andExpect(status().isConflict());
        assertThat(mine(two).path("state").asText()).isEqualTo("REVIEW");
        assertThat(getAs(two.token(),"/api/earnings").json().path("reservedKopecks").asLong()).isZero();
        request(two,2000,200,address).andExpect(status().isCreated());
        JsonNode check=report(key).at("/reviews/0");
        assertThat(check.has("address")).isFalse();
        String path=ADMIN+"/"+key+"/reviews/"+check.get("id").asLong();
        postAs(superAdmin(),Map.of("approve",true),path).andExpect(status().isNoContent());
        postAs(superAdmin(),Map.of("approve",false),path).andExpect(status().isConflict());
        request(two,2000,0,address).andExpect(status().isCreated());
        String different=address();
        request(one,2000,0,different).andExpect(status().isCreated());
        request(two,2000,0,different).andExpect(status().isConflict());
        long stale=report(key).at("/reviews/0/id").asLong();
        assertThat(stale).isPositive();
        expire(two);
        assertThat(report(key).get("reviews")).isEmpty();
        postAs(superAdmin(),Map.of("approve",true),ADMIN+"/"+key+"/reviews/"+stale).andExpect(status().isConflict());
    }

    @Test
    void parallelLastSeatAndConcurrentLimit() throws Exception {
        String key=code(1);
        Actor a=newCreator(),b=newCreator();
        assertThat(race(()->activate(a,key).status(),()->activate(b,key).status()))
                .containsExactlyInAnyOrder(200,409);
        Actor winner=mine(a).get("state").asText().equals("WAITING")?a:b;
        earn(winner);
        String addr=address();
        assertThat(race(()->request(winner,4000,0,addr).status(),()->request(winner,4000,0,addr).status()))
                .containsExactlyInAnyOrder(201,409);
        assertThat(mine(winner).path("remainingKopecks").asLong()).isEqualTo(100);
    }
    private static List<Integer> race(Callable<Integer> one,Callable<Integer> two) throws Exception {
        CyclicBarrier barrier=new CyclicBarrier(2);
        try(var pool=Executors.newFixedThreadPool(2)) {
            var a=pool.submit(()->{barrier.await(10,TimeUnit.SECONDS);return one.call();});
            var b=pool.submit(()->{barrier.await(10,TimeUnit.SECONDS);return two.call();});
            return List.of(a.get(20,TimeUnit.SECONDS),b.get(20,TimeUnit.SECONDS));
        }
    }
}
