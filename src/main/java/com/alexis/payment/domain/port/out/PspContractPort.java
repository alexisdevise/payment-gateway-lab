package com.alexis.payment.domain.port.out;

import com.alexis.payment.domain.model.MerchantId;
import com.alexis.payment.domain.model.PspContract;

import java.util.Optional;

public interface PspContractPort {

    /** Contract used to route a new authorization (highest priority active contract). */
    Optional<PspContract> findActiveContract(MerchantId merchantId);

    /**
     * Merchant's current contract with {@code pspCode}. Only a fallback for follow-ups of payments stored without
     * their PSP account (before V3): the account a payment was sent on is stored with it.
     */
    Optional<PspContract> findContract(MerchantId merchantId, String pspCode);
}
