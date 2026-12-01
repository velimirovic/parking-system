package com.sep.bank.mobile;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.sep.bank.account.Account;
import com.sep.bank.account.AccountRepository;
import com.sep.bank.common.exception.ApiException;
import com.sep.bank.customer.BankCustomer;
import com.sep.bank.customer.BankCustomerRepository;
import com.sep.bank.mobile.MobileDtos.AccountView;
import com.sep.bank.mobile.MobileDtos.Profile;
import com.sep.bank.mobile.MobileDtos.TransactionView;
import com.sep.bank.transaction.BankTransaction;
import com.sep.bank.transaction.BankTransactionRepository;

import lombok.RequiredArgsConstructor;

/** Računi i poslednja plaćanja prijavljenog klijenta. */
@Service
@RequiredArgsConstructor
public class MobileAccountService {

    private final BankCustomerRepository customerRepository;
    private final AccountRepository accountRepository;
    private final BankTransactionRepository transactionRepository;

    @Transactional(readOnly = true)
    public Profile profile(UUID customerId) {
        BankCustomer customer = customerRepository.findById(customerId)
                .orElseThrow(() -> ApiException.notFound("Klijent ne postoji"));
        List<AccountView> accounts = accountRepository.findByCustomerIdOrderByCreatedAt(customerId).stream()
                .map(a -> new AccountView(a.getAccountNumber(), a.getCurrency(), a.getBalance(), a.getReserved(),
                        a.getBalance().subtract(a.getReserved())))
                .toList();
        return new Profile(customer.getFullName(), customer.getUsername(), accounts);
    }

    @Transactional(readOnly = true)
    public List<TransactionView> transactions(UUID customerId) {
        List<UUID> accountIds = accountRepository.findByCustomerIdOrderByCreatedAt(customerId).stream()
                .map(Account::getId).toList();
        if (accountIds.isEmpty()) {
            return List.of();
        }
        List<BankTransaction> list = transactionRepository.findTop20ByPayerAccountIdInOrderByCreatedAtDesc(accountIds);
        Map<UUID, String> payees = accountRepository.findAllById(list.stream().map(BankTransaction::getPayeeAccountId)
                        .distinct().toList()).stream()
                .collect(Collectors.toMap(Account::getId, Account::getHolderName, (a, b) -> a));
        return list.stream().map(t -> new TransactionView(t.getGlobalTransactionId(), t.getType(), t.getStatus(),
                t.getResponseCode(), payees.getOrDefault(t.getPayeeAccountId(), "—"), t.getAmount(), t.getCurrency(),
                t.getDebitAmount(), t.getDebitCurrency(), t.getCardLast4(), t.getCreatedAt())).toList();
    }
}
