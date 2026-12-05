package br.dev.pedro.tenantpayments;

record PaymentEvent(String eventId, String paymentId, String type, Long amountCents, String currency) {
    boolean isValidConfirmation() {
        return validId(eventId) && validId(paymentId) && "payment.confirmed".equals(type)
                && amountCents != null && amountCents > 0
                && currency != null && currency.matches("[A-Z]{3}");
    }

    private static boolean validId(String id) {
        return id != null && id.matches("[A-Za-z0-9_-]{1,96}");
    }
}
