package com.dogecoding.android_embedded.sample.smokesignals.optical

import android.content.Context
import android.util.AttributeSet
import androidx.core.widget.NestedScrollView

/**
 * [NestedScrollView] that enforces an upper bound on its measured height ([maxHeightPx]).
 *
 * Standard Android [android.widget.ScrollView] and [NestedScrollView] ignore `android:maxHeight`,
 * causing wrap-content cards and dialogs with large text payloads to overflow off-screen instead
 * of scrolling. Setting [maxHeightPx] lets short content stay compact while capping tall content
 * so it scrolls cleanly inside its parent container.
 */
class MaxHeightNestedScrollView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : NestedScrollView(context, attrs, defStyleAttr) {

    var maxHeightPx: Int = 0
        set(value) {
            if (field != value) {
                field = value
                requestLayout()
            }
        }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val cappedHeightSpec = if (maxHeightPx > 0) {
            val mode = MeasureSpec.getMode(heightMeasureSpec)
            val size = MeasureSpec.getSize(heightMeasureSpec)
            when (mode) {
                MeasureSpec.UNSPECIFIED ->
                    MeasureSpec.makeMeasureSpec(maxHeightPx, MeasureSpec.AT_MOST)
                MeasureSpec.AT_MOST ->
                    MeasureSpec.makeMeasureSpec(minOf(size, maxHeightPx), MeasureSpec.AT_MOST)
                MeasureSpec.EXACTLY ->
                    MeasureSpec.makeMeasureSpec(minOf(size, maxHeightPx), MeasureSpec.EXACTLY)
                else -> heightMeasureSpec
            }
        } else {
            heightMeasureSpec
        }
        super.onMeasure(widthMeasureSpec, cappedHeightSpec)
    }
}
