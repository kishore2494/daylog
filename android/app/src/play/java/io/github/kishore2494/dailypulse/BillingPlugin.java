package io.github.kishore2494.dailypulse;

import androidx.annotation.NonNull;

import com.android.billingclient.api.AcknowledgePurchaseParams;
import com.android.billingclient.api.BillingClient;
import com.android.billingclient.api.BillingClientStateListener;
import com.android.billingclient.api.BillingFlowParams;
import com.android.billingclient.api.BillingResult;
import com.android.billingclient.api.PendingPurchasesParams;
import com.android.billingclient.api.ProductDetails;
import com.android.billingclient.api.Purchase;
import com.android.billingclient.api.PurchasesUpdatedListener;
import com.android.billingclient.api.QueryProductDetailsParams;
import com.android.billingclient.api.QueryPurchasesParams;
import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * DaylogBilling — the "support Daylog" tip jar, through Google Play Billing.
 *
 * WHY PLAY BILLING AND NOT A UPI LINK. Play's Payments policy mentions donations exactly
 * once: Play Billing "must not be used" for TAX EXEMPT donations. Daylog is one person, not
 * a registered nonprofit, so that carve-out does not apply — and the anti-steering rule
 * forbids an in-app button, webview or link that leads to any other payment method, and
 * names the Play listing itself too. So for an in-app ask there is exactly one legal rail,
 * and this is it. A zero-cut UPI link is fine on the WEBSITE, which is outside the app.
 *
 * WHAT A DONATION BUYS: nothing. No feature, no badge, no stored "supporter" flag anywhere.
 * That is deliberate twice over — it is the honest thing, and the moment money changed any
 * in-app state this would stop being a tip and become a digital purchase with all the
 * obligations that carry.
 *
 * Consumables are consumed immediately so a person can give again; the subscription is
 * acknowledged and then forgotten about. Nothing is written to the app's store either way.
 */
@CapacitorPlugin(name = "DaylogBilling")
public class BillingPlugin extends Plugin implements PurchasesUpdatedListener {

    /** Must match the product IDs created in Play Console exactly. */
    static final List<String> TIPS = Arrays.asList(
            "daylog_tip_small", "daylog_tip_medium", "daylog_tip_large");
    static final String SUB = "daylog_support_monthly";

    private BillingClient client;
    private final Map<String, ProductDetails> found = new HashMap<>();
    private PluginCall pending;        // the buy() call awaiting the Play sheet's outcome

    private synchronized BillingClient client() {
        if (client == null) {
            client = BillingClient.newBuilder(getContext())
                    .setListener(this)
                    // Billing 8 removed the no-arg form; tips are one-time products.
                    .enablePendingPurchases(PendingPurchasesParams.newBuilder().enableOneTimeProducts().build())
                    // Reconnects by itself — onBillingServiceDisconnected below never retried.
                    .enableAutoServiceReconnection()
                    .build();
        }
        return client;
    }

    /** Connect, then run `then`. Never throws into JS — callers get {available:false}. */
    private void connected(Runnable then, PluginCall failTo) {
        BillingClient c = client();
        if (c.isReady()) { then.run(); return; }
        c.startConnection(new BillingClientStateListener() {
            @Override public void onBillingSetupFinished(@NonNull BillingResult r) {
                if (r.getResponseCode() == BillingClient.BillingResponseCode.OK) { settleOld(); then.run(); }
                else if (failTo != null) {
                    JSObject o = new JSObject();
                    o.put("available", false);
                    o.put("reason", "billing unavailable (" + r.getResponseCode() + ")");
                    failTo.resolve(o);
                }
            }
            @Override public void onBillingServiceDisconnected() { /* retried on next call */ }
        });
    }

    /**
     * Build 135: a tip that was paid while Daylog was closed (a slow payment, or the app was killed right
     * after paying). Not finished, Play gives the money back after three days and refuses the same amount until then.
     */
    private void settleOld() {
        for (String t : new String[] { BillingClient.ProductType.INAPP, BillingClient.ProductType.SUBS }) {
            try {
                client().queryPurchasesAsync(QueryPurchasesParams.newBuilder().setProductType(t).build(),
                        (r, list) -> { for (Purchase p : list) settle(p); });
            } catch (Exception ignored) {}
        }
    }

    /**
     * What Play actually offers, with REAL localised prices. The web layer renders nothing
     * until this returns products — so a half-configured Play Console can never produce a
     * donate card with invented amounts in it.
     */
    @PluginMethod
    public void products(PluginCall call) {
        connected(() -> {
            final JSArray out = new JSArray();
            final int[] waiting = { 2 };

            QueryProductDetailsParams.Product.Builder b;
            List<QueryProductDetailsParams.Product> inapp = new ArrayList<>();
            for (String id : TIPS) {
                inapp.add(QueryProductDetailsParams.Product.newBuilder()
                        .setProductId(id).setProductType(BillingClient.ProductType.INAPP).build());
            }
            List<QueryProductDetailsParams.Product> subs = Collections.singletonList(
                    QueryProductDetailsParams.Product.newBuilder()
                            .setProductId(SUB).setProductType(BillingClient.ProductType.SUBS).build());

            final Runnable done = () -> {
                synchronized (waiting) {
                    if (--waiting[0] > 0) return;
                    JSObject o = new JSObject();
                    o.put("available", out.length() > 0);
                    o.put("products", out);
                    call.resolve(o);
                }
            };

            client().queryProductDetailsAsync(
                QueryProductDetailsParams.newBuilder().setProductList(inapp).build(),
                (r, res) -> {
                    for (ProductDetails p : res.getProductDetailsList()) {
                        found.put(p.getProductId(), p);
                        JSObject j = new JSObject();
                        j.put("id", p.getProductId());
                        j.put("type", "once");
                        j.put("title", p.getName());
                        ProductDetails.OneTimePurchaseOfferDetails d = p.getOneTimePurchaseOfferDetails();
                        j.put("price", d != null ? d.getFormattedPrice() : "");
                        j.put("micros", d != null ? d.getPriceAmountMicros() : 0);
                        out.put(j);
                    }
                    done.run();
                });

            client().queryProductDetailsAsync(
                QueryProductDetailsParams.newBuilder().setProductList(subs).build(),
                (r, res) -> {
                    for (ProductDetails p : res.getProductDetailsList()) {
                        found.put(p.getProductId(), p);
                        List<ProductDetails.SubscriptionOfferDetails> offers = p.getSubscriptionOfferDetails();
                        if (offers == null || offers.isEmpty()) continue;
                        ProductDetails.SubscriptionOfferDetails off = offers.get(0);
                        JSObject j = new JSObject();
                        j.put("id", p.getProductId());
                        j.put("type", "monthly");
                        j.put("title", p.getName());
                        j.put("token", off.getOfferToken());
                        if (!off.getPricingPhases().getPricingPhaseList().isEmpty()) {
                            j.put("price", off.getPricingPhases().getPricingPhaseList().get(0).getFormattedPrice());
                        }
                        out.put(j);
                    }
                    done.run();
                });
        }, call);
    }

    @PluginMethod
    public void buy(PluginCall call) {
        final String id = call.getString("id", "");
        connected(() -> {
            ProductDetails p = found.get(id);
            if (p == null) { call.reject("unknown product: " + id); return; }
            BillingFlowParams.ProductDetailsParams.Builder pb =
                    BillingFlowParams.ProductDetailsParams.newBuilder().setProductDetails(p);
            List<ProductDetails.SubscriptionOfferDetails> offers = p.getSubscriptionOfferDetails();
            if (offers != null && !offers.isEmpty()) pb.setOfferToken(offers.get(0).getOfferToken());
            pending = call;
            call.setKeepAlive(true);
            BillingResult r = client().launchBillingFlow(getActivity(),
                    BillingFlowParams.newBuilder()
                            .setProductDetailsParamsList(Collections.singletonList(pb.build()))
                            .build());
            if (r.getResponseCode() != BillingClient.BillingResponseCode.OK) {
                pending = null; call.setKeepAlive(false);
                JSObject o = new JSObject(); o.put("status", "failed");
                o.put("reason", "could not open the payment sheet (" + r.getResponseCode() + ")");
                call.resolve(o);
            }
        }, call);
    }

    @Override
    public void onPurchasesUpdated(@NonNull BillingResult result, List<Purchase> purchases) {
        PluginCall call = pending; pending = null;
        String status;
        int code = result.getResponseCode();
        if (code == BillingClient.BillingResponseCode.USER_CANCELED) status = "cancelled";
        else if (code != BillingClient.BillingResponseCode.OK || purchases == null) status = "failed";
        else {
            status = "thanks";
            for (Purchase pu : purchases) {
                if (pu.getPurchaseState() == Purchase.PurchaseState.PENDING) status = "pending";   // no money has moved yet
                settle(pu);
            }
        }
        if (call != null) {
            JSObject o = new JSObject();
            o.put("status", status);
            if ("failed".equals(status) && code != BillingClient.BillingResponseCode.USER_CANCELED) {
                o.put("reason", "code " + code);
            }
            call.setKeepAlive(false);
            call.resolve(o);
        }
    }

    /**
     * A tip is consumed straight away so the same person can give again later; a
     * subscription is acknowledged so Play does not refund it after three days. Nothing is
     * recorded on the device — a donation buys nothing, so there is nothing to remember.
     */
    private void settle(Purchase pu) {
        if (pu.getPurchaseState() != Purchase.PurchaseState.PURCHASED) return;
        boolean isSub = pu.getProducts().contains(SUB);
        if (isSub) {
            if (pu.isAcknowledged()) return;
            client().acknowledgePurchase(
                    AcknowledgePurchaseParams.newBuilder().setPurchaseToken(pu.getPurchaseToken()).build(),
                    r -> { });
        } else {
            client().consumeAsync(
                    com.android.billingclient.api.ConsumeParams.newBuilder()
                            .setPurchaseToken(pu.getPurchaseToken()).build(),
                    (r, token) -> { });
        }
    }
}
