/******************************************************************************
 |
 | Copyright (c) 2018 streamingnology Inc (https://github.com/streamingnology)
 |
 | This file is part of HTTP Server
 |
 | Permission is hereby granted, free of charge, to any person obtaining a copy
 | of this software and associated documentation files (the "Software"), to deal
 | in the Software without restriction, including without limitation the rights
 | to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 | copies of the Software, and to permit persons to whom the Software is
 | furnished to do so, subject to the following conditions:
 |
 | The above copyright notice and this permission notice shall be included in all
 | opies or substantial portions of the Software.
 |
 | THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 | MPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 | FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 | AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 | LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 | OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 | OFTWARE.
 ******************************************************************************/

package com.streamingnology.httpserver;

import android.content.res.Configuration;
import android.os.Bundle;
import android.util.Log;
import android.view.View;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;
import androidx.fragment.app.Fragment;
import androidx.fragment.app.FragmentManager;
import androidx.fragment.app.FragmentPagerAdapter;
import androidx.viewpager.widget.ViewPager;

import com.google.android.gms.ads.AdListener;
import com.google.android.gms.ads.AdRequest;
import com.google.android.gms.ads.AdView;
import com.google.android.gms.ads.LoadAdError;
import com.google.android.gms.ads.MobileAds;
import com.google.android.material.bottomnavigation.BottomNavigationView;

import java.util.concurrent.atomic.AtomicBoolean;

public class MainActivity extends AppCompatActivity {

  private static final String TAG = "MainActivity";

  private ViewPager mViewPager;
  private BottomNavigationView bottomNav;
  private AdView adView;
  private boolean adLoaded = false;
  private boolean adLoading = false;
  private boolean isGatheringConsent = false;

  private GoogleMobileAdsConsentManager googleMobileAdsConsentManager;
  private final AtomicBoolean isMobileAdsInitializeCalled = new AtomicBoolean(false);
  private volatile boolean adsReady = false;

  @Override
  protected void onCreate(Bundle savedInstanceState) {
    super.onCreate(savedInstanceState);
    WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
    setContentView(R.layout.activity_main);

    boolean isNightMode =
        (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
            == Configuration.UI_MODE_NIGHT_YES;
    WindowInsetsControllerCompat insetsController =
        WindowCompat.getInsetsController(getWindow(), getWindow().getDecorView());
    if (insetsController != null) {
      insetsController.setAppearanceLightStatusBars(!isNightMode);
      insetsController.setAppearanceLightNavigationBars(!isNightMode);
    }

    setupEdgeToEdgeInsets();

    SectionsPagerAdapter pagerAdapter =
        new SectionsPagerAdapter(
            getSupportFragmentManager(),
            FragmentPagerAdapter.BEHAVIOR_RESUME_ONLY_CURRENT_FRAGMENT);

    mViewPager = findViewById(R.id.container);
    mViewPager.setOffscreenPageLimit(2);
    mViewPager.setAdapter(pagerAdapter);

    bottomNav = findViewById(R.id.bottom_nav);
    bottomNav.setOnItemSelectedListener(
        item -> {
          int id = item.getItemId();
          if (id == R.id.nav_server) {
            mViewPager.setCurrentItem(0, true);
            return true;
          } else if (id == R.id.nav_settings) {
            mViewPager.setCurrentItem(1, true);
            return true;
          } else if (id == R.id.nav_about) {
            mViewPager.setCurrentItem(2, true);
            return true;
          }
          return false;
        });

    mViewPager.addOnPageChangeListener(
        new ViewPager.SimpleOnPageChangeListener() {
          @Override
          public void onPageSelected(int position) {
            if (position == 0) {
              bottomNav.setSelectedItemId(R.id.nav_server);
            } else if (position == 1) {
              bottomNav.setSelectedItemId(R.id.nav_settings);
            } else if (position == 2) {
              bottomNav.setSelectedItemId(R.id.nav_about);
            }
          }
        });

    adView = findViewById(R.id.ad_view);
    if (adView != null) {
      adView.setAdListener(
          new AdListener() {
            @Override
            public void onAdLoaded() {
              adLoading = false;
              adLoaded = true;
              Log.d(TAG, "Banner ad loaded.");
            }

            @Override
            public void onAdFailedToLoad(@NonNull LoadAdError loadAdError) {
              adLoading = false;
              adLoaded = false;
              Log.w(TAG, "Banner ad failed to load: " + loadAdError);
            }
          });
    }

    googleMobileAdsConsentManager =
        GoogleMobileAdsConsentManager.getInstance(getApplicationContext());
    requestConsentAndInitializeAds();
  }

  private void requestConsentAndInitializeAds() {
    if (googleMobileAdsConsentManager == null || isGatheringConsent) {
      return;
    }
    if (googleMobileAdsConsentManager.canRequestAds()) {
      initializeMobileAdsSdk();
    }
    isGatheringConsent = true;
    googleMobileAdsConsentManager.gatherConsent(
        this,
        consentError -> {
          isGatheringConsent = false;
          if (consentError != null) {
            Log.w(
                TAG,
                String.format(
                    "UMP consent error (%d): %s",
                    consentError.getErrorCode(), consentError.getMessage()));
          }
          if (googleMobileAdsConsentManager.canRequestAds()) {
            initializeMobileAdsSdk();
          }
          notifyFragmentsUpdated();
        });
  }

  private void setupEdgeToEdgeInsets() {
    final View appBar = findViewById(R.id.appbar);
    final View navBar = findViewById(R.id.bottom_nav);

    ViewCompat.setOnApplyWindowInsetsListener(
        findViewById(R.id.main_content),
        (v, windowInsets) -> {
          Insets bars =
              windowInsets.getInsets(
                  WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout());
          appBar.setPadding(bars.left, bars.top, bars.right, 0);
          navBar.setPadding(bars.left, 0, bars.right, bars.bottom);
          return windowInsets;
        });
  }

  private void initializeMobileAdsSdk() {
    if (isMobileAdsInitializeCalled.getAndSet(true)) {
      return;
    }
    new Thread(
            () ->
                MobileAds.initialize(
                    getApplicationContext(),
                    initializationStatus ->
                        runOnUiThread(
                            () -> {
                              adsReady = true;
                              maybeLoadBannerAd();
                              notifyFragmentsUpdated();
                            })))
        .start();
  }

  private void maybeLoadBannerAd() {
    if (adView == null || adLoaded || adLoading || !adsReady) {
      return;
    }
    if (googleMobileAdsConsentManager != null && googleMobileAdsConsentManager.canRequestAds()) {
      adLoading = true;
      adView.loadAd(new AdRequest.Builder().build());
    }
  }

  public void notifyFragmentsUpdated() {
    if (isFinishing() || isDestroyed()) {
      return;
    }
    for (Fragment fragment : getSupportFragmentManager().getFragments()) {
      if (fragment instanceof PlaceholderFragment) {
        ((PlaceholderFragment) fragment).refreshUiState();
      }
    }
  }

  @Override
  protected void onPause() {
    if (adView != null) {
      adView.pause();
    }
    super.onPause();
  }

  @Override
  protected void onResume() {
    super.onResume();
    if (googleMobileAdsConsentManager != null && !googleMobileAdsConsentManager.canRequestAds()) {
      requestConsentAndInitializeAds();
    } else {
      maybeLoadBannerAd();
    }
    if (adView != null) {
      adView.resume();
    }
  }

  @Override
  protected void onDestroy() {
    if (adView != null) {
      adView.destroy();
    }
    super.onDestroy();
  }

  @SuppressWarnings("deprecation")
  public static class SectionsPagerAdapter extends FragmentPagerAdapter {

    public SectionsPagerAdapter(@NonNull FragmentManager fm, int behavior) {
      super(fm, behavior);
    }

    @NonNull
    @Override
    public Fragment getItem(int position) {
      return PlaceholderFragment.newInstance(position + 1);
    }

    @Override
    public int getCount() {
      return 3;
    }
  }
}
