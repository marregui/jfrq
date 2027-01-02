// Copyright (C) 2026 Miguel Arregui
// SPDX-License-Identifier: Apache-2.0

package dev.jfrq.core.coll;

/// A collection whose logical contents can be reset and storage reused (R9).
public interface Mutable {

    /// Releases references and keeps reusable storage (R9).
    void clear();
}
