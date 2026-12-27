package de.autoknigge.pdfwerkstatt

import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.FrameLayout
import android.widget.Toast
import com.google.android.gms.ads.AdListener
import com.google.android.gms.ads.AdRequest
import com.google.android.gms.ads.AdSize
import com.google.android.gms.ads.AdView
import com.google.android.gms.ads.FullScreenContentCallback
import com.google.android.gms.ads.LoadAdError
import com.google.android.gms.ads.MobileAds
import com.google.android.gms.ads.appopen.AppOpenAd
import com.google.android.gms.ads.interstitial.InterstitialAd
import com.google.android.gms.ads.interstitial.InterstitialAdLoadCallback
import com.google.android.ump.ConsentInformation
import com.google.android.ump.ConsentRequestParameters
import com.google.android.ump.UserMessagingPlatform

/**
 * Einwilligungsabfrage (Google UMP) und Banner am Fuß der App.
 * Der Banner-Platz ist fest reserviert, das Layout springt also nicht.
 */
class AdManager(
    private val activity: Activity,
    private val container: FrameLayout,
    private val adSettingsLink: View?,
    private val withStartAd: Boolean = false
) {
    private var started = false
    private var adsInitialized = false
    private var adView: AdView? = null
    private var retries = 0
    private val retryHandler = Handler(Looper.getMainLooper())

    fun start() {
        if (started) return
        started = true

        val info = UserMessagingPlatform.getConsentInformation(activity)

        // Hat der Nutzer früher schon entschieden, kann es sofort losgehen.
        if (info.canRequestAds()) initAds()

        info.requestConsentInfoUpdate(
            activity,
            ConsentRequestParameters.Builder().build(),
            {
                UserMessagingPlatform.loadAndShowConsentFormIfRequired(activity) {
                    updateAdSettingsLink(info)
                    if (info.canRequestAds()) initAds()
                }
            },
            {
                if (info.canRequestAds()) initAds()
            }
        )
        updateAdSettingsLink(info)
    }

    private fun updateAdSettingsLink(info: ConsentInformation) {
        val required = info.privacyOptionsRequirementStatus ==
            ConsentInformation.PrivacyOptionsRequirementStatus.REQUIRED
        adSettingsLink?.setOnClickListener {
            if (required) {
                UserMessagingPlatform.showPrivacyOptionsForm(activity) {
                    if (info.canRequestAds()) initAds()
                }
            } else {
                Toast.makeText(activity, "Für deine Region sind keine weiteren Werbe-Einstellungen nötig.", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun initAds() {
        if (adsInitialized) return
        adsInitialized = true
        MobileAds.initialize(activity) { }
        loadBanner()
        preloadInter(activity)
        if (withStartAd) loadStartAd()
    }

    /** Kurze Anzeige beim Start: nur einmal je App-Start, nur wenn sie schnell genug geladen ist. */
    private fun loadStartAd() {
        if (startAdHandled) return
        startAdHandled = true
        var timedOut = false
        val handler = Handler(Looper.getMainLooper())
        handler.postDelayed({ timedOut = true }, 4000)
        AppOpenAd.load(
            activity,
            BuildConfig.ADMOB_OPEN_ID,
            AdRequest.Builder().build(),
            object : AppOpenAd.AppOpenAdLoadCallback() {
                override fun onAdLoaded(ad: AppOpenAd) {
                    handler.removeCallbacksAndMessages(null)
                    if (timedOut || activity.isFinishing || activity.isDestroyed) return
                    ad.fullScreenContentCallback = object : FullScreenContentCallback() {}
                    ad.show(activity)
                }

                override fun onAdFailedToLoad(error: LoadAdError) {
                    handler.removeCallbacksAndMessages(null)
                }
            }
        )
    }

    private fun loadBanner() {
        val dm = activity.resources.displayMetrics
        val widthPx = if (container.width > 0) container.width else dm.widthPixels
        val widthDp = (widthPx / dm.density).toInt()

        val view = AdView(activity)
        view.adUnitId = BuildConfig.ADMOB_BANNER_ID
        view.setAdSize(AdSize.getCurrentOrientationAnchoredAdaptiveBannerAdSize(activity, widthDp))
        container.removeAllViews()
        container.addView(view)
        adView = view
        view.adListener = object : AdListener() {
            override fun onAdLoaded() {
                retries = 0
            }

            override fun onAdFailedToLoad(error: LoadAdError) {
                // Kein Fill: nach einer Pause erneut versuchen (30, 60 und 120 Sekunden).
                if (adView !== view || retries >= 3) return
                val wait = 30_000L shl retries
                retries++
                retryHandler.postDelayed({
                    if (adView === view) view.loadAd(AdRequest.Builder().build())
                }, wait)
            }
        }
        view.loadAd(AdRequest.Builder().build())
    }

    fun pause() {
        adView?.pause()
    }

    fun resume() {
        adView?.resume()
    }

    fun destroy() {
        retryHandler.removeCallbacksAndMessages(null)
        adView?.destroy()
        adView = null
    }

    companion object {
        private var startAdHandled = false
        private var inter: InterstitialAd? = null
        private var interLoading = false
        private var lastInterShown = 0L
        private const val INTER_MIN_GAP_MS = 3 * 60_000L

        /** Zwischenanzeige im Hintergrund laden (nur mit Einwilligung). */
        fun preloadInter(activity: Activity) {
            if (inter != null || interLoading) return
            if (!UserMessagingPlatform.getConsentInformation(activity).canRequestAds()) return
            interLoading = true
            InterstitialAd.load(
                activity.applicationContext,
                BuildConfig.ADMOB_INTER_ID,
                AdRequest.Builder().build(),
                object : InterstitialAdLoadCallback() {
                    override fun onAdLoaded(ad: InterstitialAd) { inter = ad; interLoading = false }
                    override fun onAdFailedToLoad(error: LoadAdError) { inter = null; interLoading = false }
                }
            )
        }

        /** Zwischenanzeige zeigen (höchstens alle 3 Minuten), danach [then]. Ist keine bereit, geht es sofort weiter. */
        fun showInter(activity: Activity, then: () -> Unit) {
            val ad = inter
            val now = System.currentTimeMillis()
            if (ad == null || activity.isFinishing || activity.isDestroyed || now - lastInterShown < INTER_MIN_GAP_MS) {
                preloadInter(activity)
                then()
                return
            }
            inter = null
            var done = false
            fun next() { if (!done) { done = true; preloadInter(activity); then() } }
            ad.fullScreenContentCallback = object : FullScreenContentCallback() {
                override fun onAdDismissedFullScreenContent() = next()
                override fun onAdFailedToShowFullScreenContent(error: com.google.android.gms.ads.AdError) = next()
                override fun onAdShowedFullScreenContent() { lastInterShown = System.currentTimeMillis() }
            }
            ad.show(activity)
        }
    }
}
