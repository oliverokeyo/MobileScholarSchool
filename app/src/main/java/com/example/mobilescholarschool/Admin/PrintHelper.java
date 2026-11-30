package com.example.mobilescholarschool.Admin;

import android.content.Context;
import android.print.PrintAttributes;
import android.print.PrintDocumentAdapter;
import android.print.PrintManager;
import android.text.TextUtils;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import androidx.fragment.app.FragmentActivity;

import com.google.firebase.firestore.DocumentSnapshot;
import com.google.firebase.firestore.FirebaseFirestore;
import com.google.firebase.firestore.Query;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Prints the list of registered (payment confirmed) or unregistered students.
 *
 * LESSON - HOW PRINTING WORKS ON ANDROID: you do not talk to a printer. You hand Android a
 * PrintDocumentAdapter and it shows the standard print screen, where the person picks a real printer,
 * or "Save as PDF" to share or archive it. The easiest adapter to get is from a WebView: we build the
 * report as a small HTML page (a table with print-friendly CSS), load it into an off-screen WebView,
 * and ask that WebView for its adapter. No permission, no library, and the same code prints a
 * 1-page or a 40-page list (the table header repeats on every page).
 */
final class PrintHelper {

    /** The WebView must stay alive until the print job has taken over, so we hold it here briefly. */
    private static WebView keepAlive;

    private PrintHelper() {}

    /**
     * @param registered true = print registered students, false = unregistered ones
     * @param department null = every department
     * @param course     null = every course
     */
    static void printStudents(FragmentActivity activity, boolean registered, String department, String course) {
        AdminUi.toast(activity, "Preparing the list…");
        Query q = FirebaseFirestore.getInstance().collection("users");
        if (department != null) q = q.whereEqualTo("department", department);
        if (course != null) q = q.whereEqualTo("course", course);

        q.limit(AdminRepo.MAX_DOCS).get().addOnSuccessListener(users ->
                PaymentIndex.load(new PaymentIndex.Callback() {
                    @Override public void onLoaded(PaymentIndex index) {
                        if (activity.isFinishing() || activity.isDestroyed()) return;
                        List<DocumentSnapshot> chosen = new ArrayList<>();
                        for (DocumentSnapshot d : users.getDocuments()) {
                            if (index.isRegistered(d.getId()) == registered) chosen.add(d);
                        }
                        if (chosen.isEmpty()) {
                            AdminUi.toast(activity, registered ? "There are no registered students to print."
                                    : "There are no unregistered students to print.");
                            return;
                        }
                        Collections.sort(chosen, (a, b) -> AdminRepo.str(a, "registrationNo")
                                .compareToIgnoreCase(AdminRepo.str(b, "registrationNo")));
                        String scope = department == null ? "All departments"
                                : course == null ? department : department + " · " + course;
                        String title = registered ? "Registered Students" : "Unregistered Students";
                        printHtml(activity, title.replace(' ', '_') + "_" + System.currentTimeMillis(),
                                buildHtml(title, scope, chosen, index, registered));
                    }
                    @Override public void onError(Exception e) {
                        AdminUi.toast(activity, AdminRepo.message(e));
                    }
                })).addOnFailureListener(e -> AdminUi.toast(activity, AdminRepo.message(e)));
    }

    // ------------------------------------------------------------------ the document

    private static String esc(String s) {
        return TextUtils.htmlEncode(s == null ? "" : s);   // a name like "O'Brien <b>" can never break the page
    }

    private static String buildHtml(String title, String scope, List<DocumentSnapshot> students,
                                    PaymentIndex index, boolean registered) {
        long totalPaid = 0;
        StringBuilder rows = new StringBuilder();
        int n = 0;
        for (DocumentSnapshot d : students) {
            long paid = index.paidBy(d.getId());
            totalPaid += paid;
            rows.append("<tr><td>").append(++n).append("</td>")
                    .append("<td>").append(esc(AdminRepo.str(d, "registrationNo"))).append("</td>")
                    .append("<td>").append(esc(AdminRepo.str(d, "idNumber"))).append("</td>")
                    .append("<td>").append(esc(AdminRepo.str(d, "fullName"))).append("</td>")
                    .append("<td>").append(esc(AdminRepo.str(d, "gender"))).append("</td>")
                    .append("<td>").append(esc(AdminRepo.str(d, "department"))).append("</td>")
                    .append("<td>").append(esc(AdminRepo.str(d, "course"))).append("</td>");
            if (registered) {
                rows.append("<td class='r'>").append(esc(AdminUi.ksh(paid))).append("</td>");
            }
            rows.append("</tr>");
        }
        String head = "<th>#</th><th>Reg. No.</th><th>Student ID</th><th>Name</th><th>Gender</th>"
                + "<th>Department</th><th>Course</th>" + (registered ? "<th class='r'>Paid</th>" : "");

        return "<!DOCTYPE html><html><head><meta charset='utf-8'><style>"
                + "body{font-family:sans-serif;color:#111;font-size:11px;margin:0}"
                + "h1{font-size:18px;margin:0 0 4px}"
                + ".meta{color:#555;margin-bottom:12px}"
                + "table{width:100%;border-collapse:collapse}"
                + "thead{display:table-header-group}"          // repeat the header on every printed page
                + "tr{page-break-inside:avoid}"                 // never split one row across two pages
                + "th,td{border:1px solid #bbb;padding:5px 6px;text-align:left}"
                + "th{background:#eee}.r{text-align:right}"
                + ".foot{margin-top:12px;font-weight:bold}"
                + "</style></head><body>"
                + "<h1>" + esc(title) + "</h1>"
                + "<div class='meta'>" + esc(scope) + " &middot; " + students.size() + " student(s)"
                + " &middot; Printed " + esc(AdminUi.dateTime(System.currentTimeMillis())) + "</div>"
                + "<table><thead><tr>" + head + "</tr></thead><tbody>" + rows + "</tbody></table>"
                + (registered ? "<div class='foot'>Total paid by listed students: " + esc(AdminUi.ksh(totalPaid)) + "</div>" : "")
                + "</body></html>";
    }

    // ------------------------------------------------------------------ hand it to Android's print service

    private static void printHtml(Context context, String jobName, String html) {
        WebView web = new WebView(context);       // never added to a screen: it only renders for the printer
        keepAlive = web;
        final boolean[] started = {false};        // onPageFinished can fire more than once
        web.setWebViewClient(new WebViewClient() {
            @Override public void onPageFinished(WebView view, String url) {
                if (started[0]) return;
                started[0] = true;
                PrintManager pm = (PrintManager) context.getSystemService(Context.PRINT_SERVICE);
                if (pm == null) {
                    AdminUi.toast(context, "Printing is not available on this device.");
                    keepAlive = null;
                    return;
                }
                PrintDocumentAdapter adapter = view.createPrintDocumentAdapter(jobName);
                pm.print(jobName, adapter, new PrintAttributes.Builder()
                        .setMediaSize(PrintAttributes.MediaSize.ISO_A4)
                        .build());
                keepAlive = null;                 // the print job now owns the adapter
            }
        });
        web.loadDataWithBaseURL(null, html, "text/html", "UTF-8", null);
    }
}
