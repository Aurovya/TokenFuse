package dev.tokenfuse;

import org.junit.jupiter.api.Test;
import java.time.Instant;
import java.util.Base64;
import static org.junit.jupiter.api.Assertions.*;

class AccountingTest {
    @Test void costIsIntegerAndOutputIsBounded() {
        assertEquals(6000,Pricing.RATES.get("deepseek-chat").charge(1000,500));
        assertEquals(2000,Pricing.RATES.get("qwen-turbo").charge(1000,500));
        assertThrows(IllegalArgumentException.class,()->Pricing.RATES.get("qwen-turbo").charge(-1,1));
        assertFalse(Pricing.fits(6000,1,6000));
        assertTrue(Pricing.fits(0,6000,6000));
        assertTrue(Pricing.fits(6000,6000,0));
    }

    @Test void dayChangesAtShanghaiMidnight() {
        long boundary=Instant.parse("2026-01-01T16:00:00Z").toEpochMilli();
        assertEquals(boundary, Ledger.midnight(boundary));
        assertEquals(boundary-86_400_000, Ledger.midnight(boundary-1));
    }

    @Test void secretCannotBeMovedBetweenProviders() {
        Vault vault=new Vault(Base64.getEncoder().encodeToString(new byte[32]));
        String encrypted=vault.seal("p","local-test");
        assertNotEquals(encrypted,vault.seal("p","local-test"));
        assertEquals("local-test",vault.open("p",encrypted));
        assertThrows(IllegalStateException.class,()->vault.open("q",encrypted));
    }
}
