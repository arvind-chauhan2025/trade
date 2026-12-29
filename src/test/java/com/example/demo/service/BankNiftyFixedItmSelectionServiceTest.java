package com.example.demo.service;

import com.example.demo.config.BankNiftyProperties;
import com.example.demo.dto.OptionContract;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class BankNiftyFixedItmSelectionServiceTest {

    private final LocalDate expiry = LocalDate.of(2026, 9, 15);

    private OptionContract contract(double strike, String type) {
        String identity = expiry + "-" + strike + "-" + type;
        return new OptionContract(identity, "BANKNIFTY-" + identity, "BANKNIFTY",
                "NFO", "OPTIDX", expiry, strike, type, 1);
    }

    @Test
    void selectsFixedItmPairUsingBankNiftyStrikeStep() {
        BankNiftyProperties properties = new BankNiftyProperties();
        properties.setItmDepth(1);
        var selection = new BankNiftyFixedItmSelectionService(properties).select(
                List.of(contract(50000, "CE"), contract(50200, "PE")),
                50067, expiry.minusDays(1));

        assertEquals(50000, selection.ce().strike());
        assertEquals(50200, selection.pe().strike());
        assertEquals(expiry, selection.expiry());
    }

    @Test
    void appliesBankNiftyItmDepthIndependently() {
        BankNiftyProperties properties = new BankNiftyProperties();
        properties.setItmDepth(2);
        var selection = new BankNiftyFixedItmSelectionService(properties).select(
                List.of(contract(49900, "CE"), contract(50300, "PE")),
                50067, expiry.minusDays(1));

        assertEquals(49900, selection.ce().strike());
        assertEquals(50300, selection.pe().strike());
    }

    @Test
    void rejectsMissingExactFixedItmStrike() {
        BankNiftyProperties properties = new BankNiftyProperties();
        assertThrows(IllegalStateException.class, () ->
                new BankNiftyFixedItmSelectionService(properties).select(
                        List.of(contract(50000, "CE")), 50067, expiry.minusDays(1)));
    }
}
