/*
 * This file is a part of Telegram X
 * Copyright © 2014 (tgx-android@pm.me)
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program. If not, see <https://www.gnu.org/licenses/>.
 *
 * File created on 21/10/2016
 */
package org.thunderdog.challegram.component.attach;

import android.Manifest;
import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.content.Context;
import android.content.pm.PackageManager;
import android.location.Location;
import android.os.Build;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.thunderdog.challegram.BaseActivity;
import org.thunderdog.challegram.R;
import org.thunderdog.challegram.helper.LocationHelper;
import org.thunderdog.challegram.navigation.HeaderView;
import org.thunderdog.challegram.navigation.ViewController;
import org.thunderdog.challegram.theme.ColorId;
import org.thunderdog.challegram.theme.Theme;
import org.thunderdog.challegram.tool.Intents;
import org.thunderdog.challegram.tool.Screen;
import org.thunderdog.challegram.tool.UI;
import org.thunderdog.challegram.util.ActivityPermissionResult;
import org.thunderdog.challegram.widget.CircleButton;
import org.thunderdog.challegram.widget.ShadowView;

import me.vkryl.android.AnimatorUtils;
import me.vkryl.android.widget.FrameLayoutFix;
import me.vkryl.core.lambda.CancellableRunnable;

/**
 * Вибір місця без сервісів Google: визначає поточні координати, але саму карту не малює.
 */
public class MediaLocationMapView extends FrameLayoutFix implements View.OnClickListener, ActivityPermissionResult, LocationHelper.LocationChangeListener {
  public interface Callback {
    void onLocationUpdate (Location location, boolean custom, boolean gpsLocated, boolean preventRequest, boolean isSmallZoom);
    void onForcedLocationReset ();
  }

  // Data
  private Callback callback;

  private Location lastMyLocation;
  private Location currentLocation;

  // Children

  private ImageView pinView;
  private CircleButton myLocationButton;

  public static int getMapHeight (boolean big) {
    int defaultSize = Screen.dp(150f);
    return big ? Math.max(Screen.smallestSide() - HeaderView.getSize(false) - Screen.dp(60f), defaultSize) : defaultSize;
  }

  public MediaLocationMapView (Context context) {
    super(context);
    this.locationHelper = new LocationHelper(context, this, true, false);
  }

  private final LocationHelper locationHelper;
  private boolean isDestroyed;
  private MediaLocationPointView locationPointView;

  public void init (ViewController<?> themeProvider, MediaLocationPointView pointView, boolean big) {
    locationPointView = pointView;

    int mapHeight = getMapHeight(big);

    FrameLayoutFix.LayoutParams params;
    params = FrameLayoutFix.newParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER);
    params.bottomMargin = Screen.dp(18f);
    pinView = new ImageView(getContext());
    pinView.setImageResource(R.drawable.ic_map_pin_44);
    pinView.setLayoutParams(params);
    addView(pinView);

    // My button

    int padding = Screen.dp(4f);
    params = FrameLayoutFix.newParams(Screen.dp(40f) + padding * 2, Screen.dp(40f) + padding * 2, Gravity.RIGHT | Gravity.BOTTOM);
    params.bottomMargin = Screen.dp(16f) - padding;
    params.rightMargin = Screen.dp(16f) - padding;

    myLocationButton = new CircleButton(getContext()) {
      @Override
      public boolean onTouchEvent (MotionEvent event) {
        return (event.getAction() != MotionEvent.ACTION_DOWN || (getAlpha() != 0f && !myLocationButtonAnimating)) && super.onTouchEvent(event);
      }
    };
    themeProvider.addThemeInvalidateListener(myLocationButton);
    myLocationButton.init(R.drawable.baseline_gps_fixed_24, 40f, 4f, ColorId.circleButtonOverlay, ColorId.circleButtonOverlayIcon);
    myLocationButton.setId(R.id.btn_gps);
    myLocationButton.setAlpha(0f);
    myLocationButton.setOnClickListener(this);
    myLocationButton.setLayoutParams(params);
    addView(myLocationButton);

    // Shadow

    ShadowView shadowView = new ShadowView(getContext());
    shadowView.setSimpleTopShadow(true);
    params = FrameLayoutFix.newParams(shadowView.getLayoutParams());
    params.gravity = Gravity.BOTTOM;
    shadowView.setLayoutParams(params);
    themeProvider.addThemeInvalidateListener(shadowView);
    addView(shadowView);

    // Global

    setBackgroundColor(Theme.placeholderColor());
    themeProvider.addThemeBackgroundColorListener(this, ColorId.placeholder);
    setLayoutParams(FrameLayoutFix.newParams(ViewGroup.LayoutParams.MATCH_PARENT, mapHeight, Gravity.TOP));

    currentLocation = MediaLocationFinder.instance().getLastKnownLocation();
    checkLocationSettings(false, false);
  }

  @Override
  public void onClick (View v) {
    if (v.getId() == R.id.btn_gps) {
      checkLocationSettings(true, false);
    }
  }

  public void setCallback (Callback callback) {
    this.callback = callback;
  }

  // Set custom position

  private boolean userForcedLocation;

  public void setMarkerPosition (double lat, double lng) {
    Location location = new Location("network");
    location.setLatitude(lat);
    location.setLongitude(lng);

    userForcedLocation = true;

    positionMarker(location);
  }

  private void clearForcedLocation () {
    if (userForcedLocation) {
      userForcedLocation = false;
      if (callback != null) {
        callback.onForcedLocationReset();
      }
    }
  }

  // Життєвий цикл (викликається з MediaBottomLocationController)

  public void onPauseMap () { }

  public void onResumeMap () { }

  public void onDestroyMap () {
    isDestroyed = true;
    locationHelper.cancel();
    locationHelper.destroy();
  }

  private void positionMarker (Location location) {
    currentLocation = location;
    setShowMyLocationButton(userForcedLocation);
    if (callback != null) {
      callback.onLocationUpdate(location, userForcedLocation, lastMyLocation != null, userForcedLocation, false);
    }
  }

  // buttons

  private boolean myLocationButtonShowing;
  private boolean myLocationButtonAnimating;
  private ValueAnimator myLocationButtonAnimator;
  private float myLocationButtonFactor;

  private void setShowMyLocationButton (boolean show) {
    if (myLocationButtonShowing != show) {
      myLocationButtonShowing = show;
      animateMyLocationButtonFactor(show ? 1f : 0f);
    }
  }

  private void animateMyLocationButtonFactor (float toFactor) {
    if (myLocationButtonAnimating) {
      myLocationButtonAnimating = false;
      if (myLocationButtonAnimator != null) {
        myLocationButtonAnimator.cancel();
        myLocationButtonAnimator = null;
      }
    }
    if (this.myLocationButtonFactor == toFactor) {
      return;
    }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT && !isAttachedToWindow()) {
      this.myLocationButtonFactor = toFactor;
      myLocationButton.setAlpha(toFactor);
      return;
    }
    myLocationButtonAnimating = true;

    final float fromFactor = this.myLocationButtonFactor;
    final float factorDiff = toFactor - fromFactor;

    myLocationButtonAnimator = AnimatorUtils.simpleValueAnimator();
    myLocationButtonAnimator.setInterpolator(AnimatorUtils.DECELERATE_INTERPOLATOR);
    myLocationButtonAnimator.setDuration(150l);
    myLocationButtonAnimator.addUpdateListener(animation -> setMyLocationButtonFactor(fromFactor + factorDiff * AnimatorUtils.getFraction(animation)));
    myLocationButtonAnimator.addListener(new AnimatorListenerAdapter() {
      @Override
      public void onAnimationEnd (Animator animation) {
        myLocationButtonAnimating = false;
        myLocationButtonAnimator = null;
      }
    });
    myLocationButtonAnimator.start();
  }

  private void setMyLocationButtonFactor (float factor) {
    if (this.myLocationButtonFactor != factor && myLocationButtonAnimating) {
      this.myLocationButtonFactor = factor;
      myLocationButton.setAlpha(factor);
    }
  }

  public void onResolutionComplete (boolean isOk) {
    locationPointView.setShowProgress(isOk);
    if (isOk) {
      checkLocationSettings(true, false);
    }
  }

  @Override
  public void onPermissionResult (int code, String[] permissions, int[] grantResults, int grantCount) {
    if (permissions.length == grantCount) {
      checkLocationSettings(true, false);
    } else if (!UI.getContext(UI.getContext()).permissions().shouldShowAccessLocationRationale()) {
      Intents.openPermissionSettings();
    }
  }

  public void onLocationPermissionOk () {
    checkLocationSettings(true, false);
  }

  public void checkLocationSettings (final boolean requestedByUser, final boolean disablePrompts) {
    if (UI.getContext(getContext()).checkLocationPermissions(false) != PackageManager.PERMISSION_GRANTED) {
      locationPointView.setShowProgress(false);
      if (requestedByUser && !disablePrompts) {
        ((BaseActivity) getContext()).requestLocationPermission(false, false, this);
      } else {
        setShowMyLocationButton(true);
      }
      return;
    }

    if (requestedByUser) {
      clearForcedLocation();
    }
    // Діалог увімкнення геолокації показуємо лише на прохання користувача
    locationHelper.receiveLocation("", null, 15000L, requestedByUser && !disablePrompts, true);
  }

  @Override
  public void onLocationResult (LocationHelper context, @NonNull String arg, @Nullable Location location) {
    if (isDestroyed || location == null) {
      return;
    }
    lastMyLocation = location;
    if (!userForcedLocation) {
      positionMarker(location);
    }
  }

  @Override
  public void onLocationRequestFailed (LocationHelper context, int errorCode, @NonNull String arg, @Nullable Location savedLocation) {
    if (isDestroyed) {
      return;
    }
    locationPointView.setShowProgress(false);
    if (savedLocation != null && !userForcedLocation) {
      positionMarker(savedLocation);
    }
    setShowMyLocationButton(true);
  }

  public Location getCurrentLocation () {
    return currentLocation;
  }
}
