package com.pomos92.imageto3d;

import android.Manifest;
import android.app.Activity;
import android.content.ContentValues;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.Base64;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import android.content.SharedPreferences;

import com.android.billingclient.api.BillingClient;
import com.android.billingclient.api.BillingClientStateListener;
import com.android.billingclient.api.BillingFlowParams;
import com.android.billingclient.api.BillingResult;
import com.android.billingclient.api.ConsumeParams;
import com.android.billingclient.api.PendingPurchasesParams;
import com.android.billingclient.api.ProductDetails;
import com.android.billingclient.api.Purchase;
import com.android.billingclient.api.QueryProductDetailsParams;
import com.android.billingclient.api.QueryPurchasesParams;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import com.google.android.gms.ads.AdError;
import com.google.android.gms.ads.AdRequest;
import com.google.android.gms.ads.FullScreenContentCallback;
import com.google.android.gms.ads.LoadAdError;
import com.google.android.gms.ads.MobileAds;
import com.google.android.gms.ads.interstitial.InterstitialAd;
import com.google.android.gms.ads.interstitial.InterstitialAdLoadCallback;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;

public class MainActivity extends Activity {
    private static final int PICK_FILE = 1;
    private WebView web;
    private ValueCallback<Uri[]> pending;
    private InterstitialAd interstitial;
    private boolean adLoading;

    // ---- 인앱 결제 + 우리 서버 ----
    /** 플레이 콘솔에 만들 '소비성' 상품 ID (서버 wrangler.toml 의 PRODUCTS 와 같아야 함) */
    static final String[] PRODUCT_IDS = {"basic_50", "basic_100", "premium_10"};
    private BillingClient billing;
    private final Map<String, ProductDetails> productDetails = new HashMap<>();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        web = new WebView(this);
        web.setBackgroundColor(0xFF050505);
        getWindow().setStatusBarColor(0xFF050505);
        getWindow().setNavigationBarColor(0xFF050505);
        setContentView(web);

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(true);
        s.setAllowFileAccessFromFileURLs(true);

        web.setWebViewClient(new WebViewClient());
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback, FileChooserParams params) {
                if (pending != null) pending.onReceiveValue(null);
                pending = callback;
                Intent i = new Intent(Intent.ACTION_GET_CONTENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType("image/*");
                try {
                    startActivityForResult(Intent.createChooser(i, "사진 고르기"), PICK_FILE);
                } catch (Exception e) {
                    pending = null;
                    return false;
                }
                return true;
            }
        });
        web.addJavascriptInterface(new Bridge(), "AndroidBridge");

        if (Build.VERSION.SDK_INT < 29
                && checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE}, 2);
        }
        web.loadUrl("file:///android_asset/www/index.html");

        if (serverEnabled()) setupBilling();

        // 광고 준비 (실패해도 앱 사용에는 영향 없음)
        try {
            MobileAds.initialize(this, status -> loadAd());
        } catch (Throwable ignored) { }
    }

    private void loadAd() {
        if (adLoading || interstitial != null) return;
        adLoading = true;
        InterstitialAd.load(this, getString(R.string.admob_interstitial_id), new AdRequest.Builder().build(),
                new InterstitialAdLoadCallback() {
                    @Override public void onAdLoaded(InterstitialAd ad) { interstitial = ad; adLoading = false; }
                    @Override public void onAdFailedToLoad(LoadAdError e) { interstitial = null; adLoading = false; }
                });
    }

    /** 전면 광고 보여주기. 닫히거나(또는 준비가 안 됐으면 바로) onAdClosed 를 JS로 알려줌 */
    private void showAd() {
        if (interstitial == null) { loadAd(); js("onAdClosed", "none"); return; }
        InterstitialAd ad = interstitial;
        interstitial = null;
        ad.setFullScreenContentCallback(new FullScreenContentCallback() {
            @Override public void onAdDismissedFullScreenContent() { loadAd(); js("onAdClosed", "shown"); }
            @Override public void onAdFailedToShowFullScreenContent(AdError e) { loadAd(); js("onAdClosed", "fail"); }
        });
        ad.show(this);
    }

    // ================= 서버 / 결제 =================

    private String serverUrl() { return getString(R.string.server_url).trim(); }
    private boolean serverEnabled() { return !serverUrl().isEmpty(); }
    private SharedPreferences prefs() { return getSharedPreferences("account", MODE_PRIVATE); }

    /** 사용자 코드. 없으면 서버에 새로 만든다 (백그라운드 스레드에서만 부르기) */
    private synchronized String ensureUser() throws Exception {
        String u = prefs().getString("user", null);
        if (u != null) return u;
        JSONObject r = new ServerClient(serverUrl(), null).register();
        u = r.getString("user");
        prefs().edit().putString("user", u).apply();
        js("onAccount", r.toString());
        return u;
    }

    private ServerClient client() throws Exception { return new ServerClient(serverUrl(), ensureUser()); }

    private void refreshAccount() {
        new Thread(() -> {
            try {
                JSONObject b = client().balance();
                b.put("user", ensureUser());
                js("onAccount", b.toString());
            } catch (Throwable e) {
                js("onAccountError", msg(e));
            }
        }).start();
    }

    private static String msg(Throwable e) { return e.getMessage() == null ? e.toString() : e.getMessage(); }

    private void setupBilling() {
        billing = BillingClient.newBuilder(this)
                .setListener((result, purchases) -> {
                    if (result.getResponseCode() == BillingClient.BillingResponseCode.OK && purchases != null) {
                        for (Purchase p : purchases) handlePurchase(p);
                    } else if (result.getResponseCode() == BillingClient.BillingResponseCode.USER_CANCELED) {
                        js("onShopMessage", "결제를 취소했어요.");
                    } else {
                        js("onShopMessage", "결제 실패: " + result.getDebugMessage() + " (" + result.getResponseCode() + ")");
                    }
                })
                .enablePendingPurchases(PendingPurchasesParams.newBuilder().enableOneTimeProducts().build())
                .build();
        connectBilling(null);
    }

    private void connectBilling(Runnable then) {
        if (billing.isReady()) { if (then != null) then.run(); return; }
        billing.startConnection(new BillingClientStateListener() {
            @Override public void onBillingSetupFinished(BillingResult r) {
                if (r.getResponseCode() == BillingClient.BillingResponseCode.OK) {
                    loadProducts();
                    recoverPurchases();
                    if (then != null) then.run();
                } else {
                    js("onShopMessage", "구글 플레이 결제에 연결하지 못했어요 (" + r.getResponseCode() + ")");
                }
            }
            @Override public void onBillingServiceDisconnected() { }
        });
    }

    private void loadProducts() {
        List<QueryProductDetailsParams.Product> list = new ArrayList<>();
        for (String id : PRODUCT_IDS) {
            list.add(QueryProductDetailsParams.Product.newBuilder()
                    .setProductId(id).setProductType(BillingClient.ProductType.INAPP).build());
        }
        billing.queryProductDetailsAsync(QueryProductDetailsParams.newBuilder().setProductList(list).build(),
                (r, res) -> {
                    JSONArray arr = new JSONArray();
                    try {
                        for (ProductDetails d : res.getProductDetailsList()) {
                            productDetails.put(d.getProductId(), d);
                            JSONObject o = new JSONObject();
                            o.put("id", d.getProductId());
                            o.put("title", d.getName());
                            ProductDetails.OneTimePurchaseOfferDetails off = d.getOneTimePurchaseOfferDetails();
                            o.put("price", off == null ? "" : off.getFormattedPrice());
                            arr.put(o);
                        }
                    } catch (Exception ignored) { }
                    js("onShop", arr.toString());
                });
    }

    /** 결제는 됐는데 앱이 꺼져서 서버에 못 알린 것들 다시 처리 */
    private void recoverPurchases() {
        billing.queryPurchasesAsync(QueryPurchasesParams.newBuilder().setProductType(BillingClient.ProductType.INAPP).build(),
                (r, purchases) -> { for (Purchase p : purchases) handlePurchase(p); });
    }

    private void handlePurchase(Purchase p) {
        if (p.getPurchaseState() == Purchase.PurchaseState.PENDING) {
            js("onShopMessage", "결제가 처리 중이에요. 끝나면 자동으로 충전돼요.");
            return;
        }
        if (p.getPurchaseState() != Purchase.PurchaseState.PURCHASED) return;
        new Thread(() -> {
            try {
                String productId = p.getProducts().get(0);
                JSONObject r = client().purchase(productId, p.getPurchaseToken());
                // 서버가 받았으니(처음이든 이미 받았든) 구글에 '써 버림' 처리 → 다시 살 수 있게
                billing.consumeAsync(ConsumeParams.newBuilder().setPurchaseToken(p.getPurchaseToken()).build(), (cr, t) -> { });
                r.put("user", ensureUser());
                js("onAccount", r.toString());
                if (r.optBoolean("granted")) js("onShopMessage", "충전됐어요! 고마워요.");
            } catch (ServerClient.ServerError e) {
                // 402/403 = 구글이 인정하지 않은 결제 → 다시 시도하지 않게 소비하지 않고 알려만 준다
                js("onShopMessage", "충전 확인 실패: " + e.getMessage());
            } catch (Throwable e) {
                js("onShopMessage", "충전 확인 실패 (인터넷 확인 후 앱을 다시 켜면 자동으로 다시 시도해요): " + msg(e));
            }
        }).start();
    }

    private void buy(String productId) {
        if (billing == null) { js("onShopMessage", "결제를 쓸 수 없어요."); return; }
        connectBilling(() -> {
            ProductDetails d = productDetails.get(productId);
            if (d == null) { js("onShopMessage", "상품 정보를 아직 못 받았어요. 잠시 뒤 다시 눌러 주세요."); loadProducts(); return; }
            new Thread(() -> {
                String uid;
                try { uid = ensureUser(); } catch (Throwable e) { js("onShopMessage", "서버 연결 실패: " + msg(e)); return; }
                runOnUiThread(() -> {
                    List<BillingFlowParams.ProductDetailsParams> l = new ArrayList<>();
                    l.add(BillingFlowParams.ProductDetailsParams.newBuilder().setProductDetails(d).build());
                    BillingResult r = billing.launchBillingFlow(this,
                            BillingFlowParams.newBuilder().setProductDetailsParamsList(l).setObfuscatedAccountId(uid).build());
                    if (r.getResponseCode() != BillingClient.BillingResponseCode.OK) {
                        js("onShopMessage", "결제 창을 열지 못했어요: " + r.getDebugMessage());
                    }
                });
            }).start();
        });
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode == PICK_FILE && pending != null) {
            Uri[] result = null;
            if (resultCode == RESULT_OK && data != null && data.getData() != null) {
                result = new Uri[]{data.getData()};
            }
            pending.onReceiveValue(result);
            pending = null;
            return;
        }
        super.onActivityResult(requestCode, resultCode, data);
    }

    @Override
    public void onBackPressed() {
        if (web.canGoBack()) web.goBack();
        else super.onBackPressed();
    }

    private void js(String fn, String arg) {
        String q = org.json.JSONObject.quote(arg);
        runOnUiThread(() -> web.evaluateJavascript("window." + fn + " && window." + fn + "(" + q + ")", null));
    }

    /** 자바스크립트에서 호출: 파일을 '다운로드' 폴더에 저장 */
    class Bridge {
        /** AI(TRELLIS)로 3D 만들기. 진행 상황은 onAiProgress, 결과(GLB base64)는 onAiDone, 실패는 onAiError 로 알려줌 */
        @JavascriptInterface
        public void aiGenerate(String imageBase64, String filename, String token) {
            new Thread(() -> {
                try {
                    byte[] img = Base64.decode(imageBase64, Base64.DEFAULT);
                    byte[] glb = new TrellisClient(token).generate(img, filename, msg -> js("onAiProgress", msg));
                    js("onAiDone", Base64.encodeToString(glb, Base64.NO_WRAP));
                } catch (Throwable e) {
                    String m = e.getMessage() == null ? e.toString() : e.getMessage();
                    js("onAiError", m);
                }
            }).start();
        }

        /** 서버(유료) 모드인지. 아니면 예전처럼 Hugging Face 무료 AI 를 쓴다 */
        @JavascriptInterface
        public boolean serverMode() { return serverEnabled(); }

        /** 남은 횟수 다시 받기 → onAccount({user, basic, premium}) */
        @JavascriptInterface
        public void account() { refreshAccount(); }

        /** 서버로 3D 만들기. engine = "basic" | "premium" */
        @JavascriptInterface
        public void aiGenerateServer(String imageBase64, String mime, String engine) {
            new Thread(() -> {
                try {
                    byte[] glb = client().generate(imageBase64, mime, engine,
                            m -> js("onAiProgress", m),
                            b -> js("onAccount", b));
                    js("onAiDone", Base64.encodeToString(glb, Base64.NO_WRAP));
                } catch (ServerClient.ServerError e) {
                    js(e.status == 402 ? "onNoCredits" : "onAiError", e.getMessage());
                } catch (Throwable e) {
                    js("onAiError", msg(e));
                }
            }).start();
        }

        @JavascriptInterface
        public void shop() {
            if (billing == null) return;
            runOnUiThread(() -> connectBilling(MainActivity.this::loadProducts));
        }

        @JavascriptInterface
        public void buy(String productId) { runOnUiThread(() -> MainActivity.this.buy(productId)); }

        /** 다른 폰에서 쓰던 복구 코드로 바꾸기. 서버에서 확인된 코드만 저장 */
        @JavascriptInterface
        public void restoreCode(String code) {
            new Thread(() -> {
                String c = code == null ? "" : code.trim();
                try {
                    JSONObject b = new ServerClient(serverUrl(), c).balance();
                    prefs().edit().putString("user", c).apply();
                    b.put("user", c);
                    js("onAccount", b.toString());
                    js("onShopMessage", "복구했어요!");
                } catch (Throwable e) {
                    js("onShopMessage", "복구 실패: " + msg(e));
                }
            }).start();
        }

        @JavascriptInterface
        public void showAd() {
            runOnUiThread(MainActivity.this::showAd);
        }

        @JavascriptInterface
        public boolean saveFile(String name, String mime, String base64) {
            try {
                byte[] bytes = Base64.decode(base64, Base64.DEFAULT);
                if (Build.VERSION.SDK_INT >= 29) {
                    ContentValues v = new ContentValues();
                    v.put(MediaStore.Downloads.DISPLAY_NAME, name);
                    v.put(MediaStore.Downloads.MIME_TYPE, mime);
                    v.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/ImageTo3D");
                    Uri uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
                    if (uri == null) return false;
                    try (OutputStream os = getContentResolver().openOutputStream(uri)) {
                        os.write(bytes);
                    }
                } else {
                    File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "ImageTo3D");
                    dir.mkdirs();
                    try (FileOutputStream os = new FileOutputStream(new File(dir, name))) {
                        os.write(bytes);
                    }
                }
                runOnUiThread(() -> Toast.makeText(MainActivity.this,
                        "다운로드/ImageTo3D 폴더에 저장했어요: " + name, Toast.LENGTH_LONG).show());
                return true;
            } catch (Exception e) {
                runOnUiThread(() -> Toast.makeText(MainActivity.this,
                        "저장 실패: " + e.getMessage(), Toast.LENGTH_LONG).show());
                return false;
            }
        }
    }
}
