package com.lifeos.trustledger.config;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/** Controls for the isolated asynchronous root signer. */
@Validated
@ConfigurationProperties("trust-ledger.root-anchor")
public class RootAnchorProperties {

    private boolean enabled;
    private String signerPrivateKey;

    @Min(1)
    @Max(128)
    private int confirmationDepth = 1;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getSignerPrivateKey() {
        return signerPrivateKey;
    }

    public void setSignerPrivateKey(String signerPrivateKey) {
        this.signerPrivateKey = signerPrivateKey;
    }

    public int getConfirmationDepth() {
        return confirmationDepth;
    }

    public void setConfirmationDepth(int confirmationDepth) {
        this.confirmationDepth = confirmationDepth;
    }
}
