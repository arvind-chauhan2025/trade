package com.example.demo.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "banknifty")
public class BankNiftyProperties {

    private boolean enabled = true;
    private String token = "26009";
    private String quoteToken = "99926009";
    private int strikeStep = 100;
    private int itmDepth = 2;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getToken() {
        return token;
    }

    public void setToken(String token) {
        this.token = token;
    }

    public String getQuoteToken() {
        return quoteToken;
    }

    public void setQuoteToken(String quoteToken) {
        this.quoteToken = quoteToken;
    }

    public int getStrikeStep() {
        return strikeStep;
    }

    public void setStrikeStep(int strikeStep) {
        this.strikeStep = strikeStep;
    }

    public int getItmDepth() {
        return itmDepth;
    }

    public void setItmDepth(int itmDepth) {
        this.itmDepth = itmDepth;
    }
}
