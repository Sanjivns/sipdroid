package org.sipdroid.sipua.phone;

/*
 * Copyright (C) 2009 The Sipdroid Open Source Project
 * Copyright (C) 2006 The Android Open Source Project
 * 
 * This file is part of Sipdroid (http://www.sipdroid.org)
 * 
 * Sipdroid is free software; you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation; either version 3 of the License, or
 * (at your option) any later version.
 * 
 * This source code is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 * 
 * You should have received a copy of the GNU General Public License
 * along with this source code; if not, write to the Free Software
 * Foundation, Inc., 59 Temple Place, Suite 330, Boston, MA  02111-1307  USA
 */

import android.content.Context;
import android.util.AttributeSet;
import android.view.View;
import android.view.ViewGroup;

public class ButtonGridLayout extends ViewGroup {

    private final int mColumns = 3;
    private int mPaddingBottom = 0,mPaddingLeft = 0,mPaddingRight = 0,mPaddingTop = 0;
    
    public ButtonGridLayout(Context context) {
        super(context);
    }

    public ButtonGridLayout(Context context, AttributeSet attrs) {
        super(context, attrs);
    }

    public ButtonGridLayout(Context context, AttributeSet attrs, int defStyle) {
        super(context, attrs, defStyle);
    }
    
    @Override
    protected void onLayout(boolean changed, int l, int t, int r, int b) {
        final int padLeft = getPaddingLeft();
        final int padTop = getPaddingTop();
        final int padRight = getPaddingRight();
        final int padBottom = getPaddingBottom();
        final int count = getChildCount();
        if (count == 0) return;

        final int rows = getRows();
        final View child0 = getChildAt(0);
        final int yInc = (getHeight() - padTop - padBottom) / rows;
        final int xInc = (getWidth() - padLeft - padRight) / mColumns;
        final int childWidth = child0.getMeasuredWidth();
        final int childHeight = child0.getMeasuredHeight();
        final int xOffset = (xInc - childWidth) / 2;
        final int yOffset = (yInc - childHeight) / 2;

        int y = padTop;
        for (int row = 0; row < rows; row++) {
            int x = padLeft;
            for (int col = 0; col < mColumns; col++) {
                int cell = row * mColumns + col;
                if (cell >= count) {
                    break;
                }
                View child = getChildAt(cell);
                child.layout(x + xOffset, y + yOffset,
                        x + xOffset + childWidth,
                        y + yOffset + childHeight);
                x += xInc;
            }
            y += yInc;
        }
    }

    private int getRows() {
        return (getChildCount() + mColumns - 1) / mColumns; 
    }
    
    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        final int count = getChildCount();
        final int padLeft = getPaddingLeft();
        final int padRight = getPaddingRight();
        final int padTop = getPaddingTop();
        final int padBottom = getPaddingBottom();

        if (count == 0) {
            setMeasuredDimension(resolveSize(padLeft + padRight, widthMeasureSpec),
                    resolveSize(padTop + padBottom, heightMeasureSpec));
            return;
        }

        View first = getChildAt(0);
        ViewGroup.LayoutParams lp = first.getLayoutParams();
        int cwSpec = (lp != null && lp.width > 0)
                ? MeasureSpec.makeMeasureSpec(lp.width, MeasureSpec.EXACTLY)
                : MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED);
        int chSpec = (lp != null && lp.height > 0)
                ? MeasureSpec.makeMeasureSpec(lp.height, MeasureSpec.EXACTLY)
                : MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED);

        first.measure(cwSpec, chSpec);
        int childWidth = first.getMeasuredWidth();
        int childHeight = first.getMeasuredHeight();
        int exactW = MeasureSpec.makeMeasureSpec(childWidth, MeasureSpec.EXACTLY);
        int exactH = MeasureSpec.makeMeasureSpec(childHeight, MeasureSpec.EXACTLY);

        for (int i = 1; i < count; i++) {
            getChildAt(i).measure(exactW, exactH);
        }

        int vGap = (int) (12 * getResources().getDisplayMetrics().density);
        int hGap = (int) (16 * getResources().getDisplayMetrics().density);
        int width = padLeft + padRight + mColumns * (childWidth + hGap);
        int height = padTop + padBottom + getRows() * (childHeight + vGap);

        width = resolveSize(width, widthMeasureSpec);
        height = resolveSize(height, heightMeasureSpec);
        setMeasuredDimension(width, height);
    }

}
