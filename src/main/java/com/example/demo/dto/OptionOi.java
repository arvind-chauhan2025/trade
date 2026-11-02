package com.example.demo.dto;

/**
 * Open Interest (OI) snapshot for a single NIFTY option/future contract, as returned by Angel One's
 * Market Data Quote API ({@code opnInterest} field, mode {@code FULL}).
 */
public record OptionOi(double strike, String optionType, double oi, double ltp) {
}
