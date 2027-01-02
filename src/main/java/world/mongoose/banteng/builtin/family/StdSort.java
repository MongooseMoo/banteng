package world.mongoose.banteng.builtin.family;

/**
 * libstdc++'s {@code std::sort}, which ToastStunt's sort() uses (list.cc sort_callback). It is not
 * stable, so the order it leaves equal elements in, and the number of comparisons it makes, can
 * only be had by taking the same steps (bits/stl_algo.h and bits/stl_heap.h).
 */
final class StdSort {
  private static final int THRESHOLD = 16;

  /** Whether {@code left} sorts before {@code right}. */
  @FunctionalInterface
  interface Less {
    boolean test(int left, int right);
  }

  private final int[] items;
  private final Less less;

  private StdSort(int[] items, Less less) {
    this.items = items;
    this.less = less;
  }

  static void sort(int[] items, Less less) {
    if (items.length > 1) {
      StdSort sorting = new StdSort(items, less);
      sorting.introsort(0, items.length, 2 * (31 - Integer.numberOfLeadingZeros(items.length)));
      sorting.insertionSort();
    }
  }

  private void introsort(int first, int end, int depth) {
    int last = end;
    for (int left = depth; last - first > THRESHOLD; left--) {
      if (left == 0) {
        heapSort(first, last - first);
        return;
      }
      int middle = first + (last - first) / 2;
      moveMedianTo(first, first + 1, middle, last - 1);
      int cut = partition(first + 1, last, first);
      introsort(cut, last, left - 1);
      last = cut;
    }
  }

  private void moveMedianTo(int result, int a, int b, int c) {
    if (lessAt(a, b)) {
      swap(result, lessAt(b, c) ? b : lessAt(a, c) ? c : a);
    } else {
      swap(result, lessAt(a, c) ? a : lessAt(b, c) ? c : b);
    }
  }

  /** The bounds checks only matter for NaNs, with which Toast reads past its array. */
  private int partition(int start, int end, int pivot) {
    int first = start;
    int last = end;
    while (true) {
      while (first < end && lessAt(first, pivot)) {
        first++;
      }
      last--;
      while (last > pivot && lessAt(pivot, last)) {
        last--;
      }
      if (first >= last) {
        return first;
      }
      swap(first, last);
      first++;
    }
  }

  private void insertionSort() {
    for (int index = 1; index < items.length; index++) {
      int item = items[index];
      int hole = index;
      if (index < THRESHOLD && less.test(item, items[0])) {
        System.arraycopy(items, 0, items, 1, index);
        hole = 0;
      } else {
        while (hole > 0 && less.test(item, items[hole - 1])) {
          items[hole] = items[hole - 1];
          hole--;
        }
      }
      items[hole] = item;
    }
  }

  private void heapSort(int first, int length) {
    for (int parent = (length - 2) / 2; parent >= 0; parent--) {
      adjustHeap(first, parent, length, items[first + parent]);
    }
    for (int last = length - 1; last > 0; last--) {
      int item = items[first + last];
      items[first + last] = items[first];
      adjustHeap(first, 0, last, item);
    }
  }

  private void adjustHeap(int first, int top, int length, int item) {
    int hole = top;
    int child = top;
    while (child < (length - 1) / 2) {
      child = 2 * (child + 1);
      if (lessAt(first + child, first + child - 1)) {
        child--;
      }
      items[first + hole] = items[first + child];
      hole = child;
    }
    if ((length & 1) == 0 && child == (length - 2) / 2) {
      child = 2 * (child + 1) - 1;
      items[first + hole] = items[first + child];
      hole = child;
    }
    while (hole > top && less.test(items[first + (hole - 1) / 2], item)) {
      items[first + hole] = items[first + (hole - 1) / 2];
      hole = (hole - 1) / 2;
    }
    items[first + hole] = item;
  }

  private boolean lessAt(int left, int right) {
    return less.test(items[left], items[right]);
  }

  private void swap(int left, int right) {
    int item = items[left];
    items[left] = items[right];
    items[right] = item;
  }
}
