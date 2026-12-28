package ru.trafficmarkering.controller;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.http.HttpStatus;
import ru.trafficmarkering.dto.transfer.PayoutBotDTO;
import ru.trafficmarkering.dto.transfer.PayoutReleaseRequestDTO;
import ru.trafficmarkering.dto.transfer.TransferRejectRequestDTO;
import ru.trafficmarkering.service.auth.CurrentUserService;
import ru.trafficmarkering.service.moderation.PayoutDesk;
import ru.trafficmarkering.service.moderation.PayoutTelegramLinks;
import ru.trafficmarkering.service.moderation.PayoutTrials;
import ru.trafficmarkering.dto.transfer.PayoutTrialRequestDTO;
import ru.trafficmarkering.dto.transfer.TransferSentRequestDTO;
import ru.trafficmarkering.dto.wallet.OperationDetailDTO;
import ru.trafficmarkering.dto.wallet.OperationRowDTO;
import ru.trafficmarkering.dto.wallet.WalletDTO;
import ru.trafficmarkering.dto.wallet.WalletOperationRequestDTO;
import ru.trafficmarkering.model.wallet.WalletTransactionStatus;
import ru.trafficmarkering.model.wallet.WalletTransactionType;
import ru.trafficmarkering.service.transfer.TransferService;
import ru.trafficmarkering.service.wallet.WalletService;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

@RestController
@RequestMapping("/api/finance")
@RequiredArgsConstructor
@Tag(name = "Finance", description = "Кабинет менеджера финансов: кошельки заказчиков, проверка пополнений, выводы и выплаты креаторам")
public class FinanceController {

    private final WalletService walletService;
    private final TransferService transferService;
    private final CurrentUserService currentUser;
    private final PayoutDesk payoutDesk;
    private final PayoutTelegramLinks payoutLinks;
    private final PayoutTrials trials;

    @Operation(summary = "Кошельки заказчиков",
            description = "Все заказчики с кошельком: свободный остаток, сумма бюджетов объявлений и начислено креаторам",
            security = @SecurityRequirement(name = "Bearer"))
    @GetMapping("/customers")
    public ResponseEntity<List<WalletDTO>> financeCustomers() {
        return ResponseEntity.ok(walletService.customers());
    }

    @Operation(summary = "Кошелёк заказчика",
            description = "404 — учётки нет; 400 — у пользователя роль без кошелька",
            security = @SecurityRequirement(name = "Bearer"))
    @GetMapping("/customers/{userId}")
    public ResponseEntity<WalletDTO> financeCustomer(@PathVariable("userId") Long userId) {
        return ResponseEntity.ok(walletService.customer(userId));
    }

    @Operation(summary = "Все операции по всем кошелькам",
            description = "Одна таблица: пополнения, резервы, начисления креаторам и выводы; у каждой строки "
                    + "откуда → куда, сумма и статус. Фильтры необязательны; новые сверху",
            security = @SecurityRequirement(name = "Bearer"))
    @GetMapping("/operations")
    public ResponseEntity<List<OperationRowDTO>> financeOperations(
            @RequestParam(value = "userId", required = false) Long userId,
            @RequestParam(value = "type", required = false) WalletTransactionType type,
            @RequestParam(value = "status", required = false) WalletTransactionStatus status) {
        return ResponseEntity.ok(walletService.operations(userId, type, status));
    }

    @Operation(summary = "Операция целиком",
            description = "Любая проводка любого кошелька; для пополнения, вывода и выплаты — ещё перевод: "
                    + "сеть и адрес, номер транзакции, скриншоты и комментарии",
            security = @SecurityRequirement(name = "Bearer"))
    @GetMapping("/operations/{publicId}")
    public ResponseEntity<OperationDetailDTO> financeOperation(@PathVariable("publicId") String publicId) {
        return ResponseEntity.ok(walletService.operation(publicId));
    }

    @Operation(summary = "Отклонить пополнение, вывод или выплату",
            description = "Пока операция открыта (PENDING или SENT): владелец кошелька видит причину. "
                    + "По выводу и выплате деньги возвращаются в кошелёк; по заявке на пополнение ничего не зачислялось, "
                    + "она просто закрывается",
            security = @SecurityRequirement(name = "Bearer"))
    @PostMapping("/operations/{publicId}/reject")
    public ResponseEntity<OperationDetailDTO> rejectOperation(@PathVariable("publicId") String publicId,
                                                              @Valid @RequestBody TransferRejectRequestDTO request) {
        return ResponseEntity.ok(transferService.reject(publicId, request));
    }

    @Operation(summary = "Заявки заказчиков на пополнение",
            description = "Короткие строки: кто, сколько, статус; открытые (PENDING, SENT) сверху",
            security = @SecurityRequirement(name = "Bearer"))
    @GetMapping("/top-ups")
    public ResponseEntity<List<OperationRowDTO>> financeTopUps() {
        return ResponseEntity.ok(transferService.topUps());
    }

    @Operation(summary = "Подтвердить поступление по заявке на пополнение",
            description = "Пока заявка открыта (PENDING или SENT): USDT пришли на адрес платформы, "
                    + "сумма зачисляется на баланс заказчика, заявка переходит в CONFIRMED",
            security = @SecurityRequirement(name = "Bearer"))
    @PostMapping("/top-ups/{publicId}/confirm")
    public ResponseEntity<OperationDetailDTO> confirmTopUp(@PathVariable("publicId") String publicId) {
        return ResponseEntity.ok(transferService.confirmTopUp(publicId));
    }

    @Operation(summary = "Вывести заказчику из кошелька",
            description = "Только из свободного остатка (409, если не хватает): USDT уже отправлены на адрес TRON "
                    + "заказчика, номер транзакции и скриншоты обязательны. Операция в SENT ждёт подтверждения заказчика",
            security = @SecurityRequirement(name = "Bearer"))
    @PostMapping("/customers/{userId}/withdrawal")
    public ResponseEntity<OperationDetailDTO> withdrawFromWallet(@PathVariable("userId") Long userId,
                                                                 @Valid @RequestBody WalletOperationRequestDTO request) {
        return ResponseEntity.status(HttpStatus.CREATED).body(transferService.withdraw(userId, request));
    }

    @Operation(summary = "Заявки креаторов на выплату",
            description = "Короткие строки: кто, сколько, статус; открытые (PENDING, SENT) сверху",
            security = @SecurityRequirement(name = "Bearer"))
    @GetMapping("/payouts")
    public ResponseEntity<List<OperationRowDTO>> financePayouts() {
        return ResponseEntity.ok(trials.includeOwn(currentUser.requirePayoutManager(), transferService.payouts()));
    }

    @Operation(summary = "Выплата креатору", security = @SecurityRequirement(name = "Bearer"))
    @GetMapping("/payouts/{publicId}")
    public OperationDetailDTO financePayout(@PathVariable String publicId) {
        if (PayoutTrials.matches(publicId)) return trials.detail(currentUser.requirePayoutManager(), publicId);
        return transferService.payout(publicId);
    }

    @Operation(summary = "Отклонить свободную заявку на выплату", security = @SecurityRequirement(name = "Bearer"))
    @PostMapping("/payouts/{publicId}/reject")
    public OperationDetailDTO rejectPayout(@PathVariable String publicId, @Valid @RequestBody TransferRejectRequestDTO body) {
        if (PayoutTrials.matches(publicId)) return trials.reject(currentUser.requirePayoutManager(), publicId, body.getReason());
        return transferService.rejectPayout(publicId, body);
    }

    @Operation(summary = "Пробная выплата без движения денег на тестовом сервере", security = @SecurityRequirement(name = "Bearer"))
    @PostMapping("/payouts/trial")
    public OperationDetailDTO trialPayout(@Valid @RequestBody PayoutTrialRequestDTO body) {
        return trials.create(currentUser.requirePayoutManager(), body.network());
    }

    @Operation(summary = "Имитировать отправку тестовой выплаты", security = @SecurityRequirement(name = "Bearer"))
    @PostMapping("/payouts/{publicId}/trial-sent")
    public OperationDetailDTO trialPayoutSent(@PathVariable String publicId, @Valid @RequestBody PayoutReleaseRequestDTO body) {
        return trials.sent(currentUser.requirePayoutManager(), publicId, body.claimedAt());
    }

    @Operation(summary = "Завершить тестовую выплату от лица креатора", security = @SecurityRequirement(name = "Bearer"))
    @PostMapping("/payouts/{publicId}/trial-confirm")
    public OperationDetailDTO confirmTrialPayout(@PathVariable String publicId) {
        return trials.finish(currentUser.requirePayoutManager(), publicId);
    }

    @Operation(summary = "Привязка Telegram для выплат", security = @SecurityRequirement(name = "Bearer"))
    @GetMapping("/payout-bot")
    public PayoutBotDTO payoutBot() {
        return payoutDesk.bot(currentUser.requirePayoutManager());
    }

    @PostMapping("/payout-bot/link")
    public PayoutTelegramLinks.Invite connectPayoutChat() {
        return payoutLinks.start(currentUser.requirePayoutManager());
    }

    @PostMapping("/payout-bot/confirm")
    public PayoutBotDTO confirmPayoutChat(@RequestBody PayoutTelegramLinks.Confirmation body) {
        var user = currentUser.requirePayoutManager();
        try {
            if (!payoutLinks.confirm(user, body.code())) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Неверный код. Проверьте сообщение бота");
            }
        } catch (DuplicateKeyException conflict) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Этот чат уже подключён к другому сотруднику");
        }
        return payoutDesk.bot(user);
    }

    @DeleteMapping("/payout-bot/link")
    public PayoutBotDTO disconnectPayoutChat() {
        var user = currentUser.requirePayoutManager();
        payoutLinks.disconnect(user);
        return payoutDesk.bot(user);
    }

    @Operation(summary = "Взять выплату в работу", security = @SecurityRequirement(name = "Bearer"))
    @PostMapping("/payouts/{publicId}/claim")
    public OperationDetailDTO claimPayout(@PathVariable String publicId) {
        if (PayoutTrials.matches(publicId)) return trials.claim(currentUser.requirePayoutManager(), publicId);
        return transferService.claimPayout(currentUser.requirePayoutManager(), publicId);
    }

    @Operation(summary = "Вернуть заявку в очередь до перевода", security = @SecurityRequirement(name = "Bearer"))
    @PostMapping("/payouts/{publicId}/release")
    public OperationDetailDTO releasePayout(@PathVariable String publicId, @Valid @RequestBody PayoutReleaseRequestDTO body) {
        if (PayoutTrials.matches(publicId)) return trials.release(currentUser.requirePayoutManager(), publicId, body.claimedAt());
        return transferService.releasePayout(currentUser.requirePayoutManager(), publicId, body.claimedAt());
    }

    @Operation(summary = "Отметить выплату отправленной",
            description = "Только из PENDING для исполнителя. Номер транзакции и скриншоты обязательны; "
                    + "заявка переходит в SENT и ждёт подтверждения креатора",
            security = @SecurityRequirement(name = "Bearer"))
    @PostMapping("/payouts/{publicId}/sent")
    public ResponseEntity<OperationDetailDTO> markPayoutSent(@PathVariable("publicId") String publicId,
                                                             @Valid @RequestBody TransferSentRequestDTO request) {
        return ResponseEntity.ok(transferService.markPayoutSent(publicId, request));
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<Map<String, String>> handleResponseStatus(ResponseStatusException e) {
        return ResponseEntity.status(e.getStatusCode())
                .body(Map.of("message", e.getReason() == null ? "Ошибка запроса" : e.getReason()));
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<Map<String, String>> handleValidation(MethodArgumentNotValidException e) {
        String message = e.getBindingResult().getFieldErrors().stream()
                .map(err -> err.getDefaultMessage())
                .distinct()
                .collect(Collectors.joining("; "));
        return ResponseEntity.badRequest()
                .body(Map.of("message", message.isBlank() ? "Некорректный запрос" : message));
    }
}
