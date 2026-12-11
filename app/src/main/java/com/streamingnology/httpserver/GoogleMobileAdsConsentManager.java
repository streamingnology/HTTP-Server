package com.streamingnology.httpserver;

import android.app.Activity;
import android.content.Context;

import com.google.android.ump.ConsentForm;
import com.google.android.ump.ConsentInformation;
import com.google.android.ump.ConsentRequestParameters;
import com.google.android.ump.FormError;
import com.google.android.ump.UserMessagingPlatform;

/**
 * Manages user consent via the Google User Messaging Platform (UMP) SDK
 * before initializing and requesting Google Mobile Ads (AdMob).
 */
public final class GoogleMobileAdsConsentManager {
  private static GoogleMobileAdsConsentManager instance;
  private final ConsentInformation consentInformation;

  public interface OnConsentGatheringCompleteListener {
    void consentGatheringComplete(FormError error);
  }

  private GoogleMobileAdsConsentManager(Context context) {
    this.consentInformation = UserMessagingPlatform.getConsentInformation(context);
  }

  public static synchronized GoogleMobileAdsConsentManager getInstance(Context context) {
    if (instance == null) {
      instance = new GoogleMobileAdsConsentManager(context.getApplicationContext());
    }
    return instance;
  }

  public boolean canRequestAds() {
    return consentInformation.canRequestAds();
  }

  public boolean isPrivacyOptionsRequired() {
    return consentInformation.getPrivacyOptionsRequirementStatus()
        == ConsentInformation.PrivacyOptionsRequirementStatus.REQUIRED;
  }

  public void gatherConsent(
      Activity activity,
      OnConsentGatheringCompleteListener onConsentGatheringCompleteListener) {
    ConsentRequestParameters params = new ConsentRequestParameters.Builder().build();

    consentInformation.requestConsentInfoUpdate(
        activity,
        params,
        () ->
            UserMessagingPlatform.loadAndShowConsentFormIfRequired(
                activity,
                formError ->
                    onConsentGatheringCompleteListener.consentGatheringComplete(formError)),
        requestConsentError ->
            onConsentGatheringCompleteListener.consentGatheringComplete(requestConsentError));
  }

  public void showPrivacyOptionsForm(
      Activity activity,
      ConsentForm.OnConsentFormDismissedListener onConsentFormDismissedListener) {
    UserMessagingPlatform.showPrivacyOptionsForm(activity, onConsentFormDismissedListener);
  }
}
