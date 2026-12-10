/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.twelve.ui.views

import android.content.Context
import android.util.AttributeSet
import android.view.ViewGroup
import androidx.annotation.AttrRes
import org.lineageos.twelve.R

/**
 * Big poster card, used for the first section of the home page.
 */
class FeaturedMediaItemView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    @AttrRes defStyleAttr: Int = com.google.android.material.R.attr.materialCardViewStyle,
) : BaseMediaItemView(context, attrs, defStyleAttr, R.layout.featured_media_item_view) {
    init {
        radius = resources.getDimension(R.dimen.home_featured_card_radius)
        layoutParams = ViewGroup.MarginLayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply {
            val spacing = resources.getDimensionPixelSize(R.dimen.home_featured_card_spacing)
            marginStart = spacing
            marginEnd = spacing
        }
    }
}
