package edu.classroom.answer;

import java.util.Collection;
import java.util.HashSet;

/** 判分：多选按完整正确集合判定，没有部分得分；单选与判断也走同一集合相等判定。 */
public final class Grading {
    private Grading() {}

    public static boolean correct(Collection<String> selected, Collection<String> correctOptionIds) {
        return new HashSet<>(selected).equals(new HashSet<>(correctOptionIds));
    }
}
