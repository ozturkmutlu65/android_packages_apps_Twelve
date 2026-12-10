/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.twelve.ui.views

import android.content.Context
import android.util.AttributeSet
import androidx.annotation.AttrRes
import org.lineageos.twelve.R

/**
 * Square cover with labels, used inside the tinted sections of the home page.
 */
class SectionMediaItemView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    @AttrRes defStyleAttr: Int = com.google.android.material.R.attr.materialCardViewStyle,
) : BaseMediaItemView(context, attrs, defStyleAttr, R.layout.section_media_item_view) {
    init {
        radius = resources.getDimension(R.dimen.home_section_item_radius)
    }
}
