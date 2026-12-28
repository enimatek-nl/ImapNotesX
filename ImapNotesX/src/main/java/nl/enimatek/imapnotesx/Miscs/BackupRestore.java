/*
 * Copyright (C) 2024-2025 - Peter Korf <peter@niendo.de>
 * and Contributors.
 *
 * This file is part of ImapNotes3.
 *
 * ImapNotes3 is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package nl.enimatek.imapnotesx.Miscs;

import static nl.enimatek.imapnotesx.ImapNotes3.GetDocumentDir;
import static nl.enimatek.imapnotesx.ImapNotes3.getAppContext;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.content.Context;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.fragment.app.DialogFragment;
import androidx.fragment.app.FragmentActivity;

import java.io.File;
import java.io.IOException;
import java.text.DateFormat;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;

import javax.mail.Message;

import nl.enimatek.imapnotesx.ImapNotes3;
import nl.enimatek.imapnotesx.R;
import nl.enimatek.imapnotesx.Sync.SyncUtils;
import eltos.simpledialogfragment.SimpleDialog;
import eltos.simpledialogfragment.SimpleProgressDialog;
import eltos.simpledialogfragment.SimpleProgressTask;
import eltos.simpledialogfragment.form.Check;
import eltos.simpledialogfragment.form.FormElement;
import eltos.simpledialogfragment.form.Hint;
import eltos.simpledialogfragment.form.Input;
import eltos.simpledialogfragment.form.SimpleFormDialog;

public class BackupRestore extends DialogFragment implements SimpleDialog.OnDialogResultListener {
    public static final String TAG = "IN_BackupDialog";
    private static final String DLG_ACCOUNTNAME = "DLG_ACCOUNTNAME";
    private static final String DLG_DIR_ACCOUNTNAME = "DLG_DIR_ACCOUNTNAME";
    private static final String DLG_BACKUP_RESTORE_DIALOG = "DLG_BACKUP_RESTORE_DIALOG";
    private static final String DLG_BACKUP_RESTORE_DIALOG_ACCOUNT = "DLG_BACKUP_RESTORE_DIALOG_ACCOUNT";
    private static final String PROGRESS_DIALOG_RESTORE = "PROGRESS_DIALOG_RESTORE";
    private static final String PROGRESS_DIALOG_BACKUP = "PROGRESS_DIALOG_BACKUP";
    private static final String DIALOG_RESTORE_NO_FILES = "DIALOG_RESTORE_NO_FILES";
    private static final String DIALOG_RESTORE_ERROR = "DIALOG_RESTORE_ERROR";
    // Everything the flow needs travels in the arguments, not in constructor fields: Android
    // re-creates a DialogFragment with its empty constructor after a configuration change, and
    // the null constructor fields then crashed it (F-Droid review 2026-12-28).
    private static final String ARG_URI = "arg_restore_uri";
    private static final String ARG_ACCOUNTS = "arg_restore_accounts";
    private final List<String> allNotes = new ArrayList<>();
    private final List<String> allMessages = new ArrayList<>();
    private final List<String> allMessageDates = new ArrayList<>();


    public BackupRestore(@NonNull Uri uri, @NonNull List<String> accountList) {
        // The list is the accounts of the app; there is no "all accounts" entry at the front any more.
        Bundle args = new Bundle();
        args.putString(ARG_URI, uri.toString());
        args.putStringArrayList(ARG_ACCOUNTS, new ArrayList<>(accountList));
        setArguments(args);
    }

    public BackupRestore() {
    }

    @Nullable
    private Uri getZipUri() {
        Bundle args = getArguments();
        String raw = args == null ? null : args.getString(ARG_URI);
        return raw == null ? null : Uri.parse(raw);
    }

    @Nullable
    private List<String> getAccountList() {
        Bundle args = getArguments();
        return args == null ? null : args.getStringArrayList(ARG_ACCOUNTS);
    }

    @NonNull
    @Override
    public Dialog onCreateDialog(@Nullable Bundle savedInstanceState) {
        AlertDialog.Builder builder = new AlertDialog.Builder(getActivity());
        // This dialog is only the carrier for the child dialogs of the restore flow.  A
        // re-created fragment must not restart the flow: its child dialog restores itself from
        // its own arguments; restarting here would stack a second flow on top (and used to crash,
        // because the constructor fields are gone after re-creation).
        if (savedInstanceState == null) {
            if (getZipUri() == null) {
                Log.e(TAG, "onCreateDialog: no archive uri in the arguments");
                dismissAllowingStateLoss();
            } else {
                RestoreArchive();
            }
        }
        return builder.create();
    }


    public void RestoreArchive() {
        try {
            List<String> dirsInZip = ZipUtils.listDirectories(getAppContext(), getZipUri());
            if (dirsInZip.isEmpty()) dirsInZip.add(""); // old zip format, notes in root
            if (dirsInZip.size() == 1) {
                SelectNotesDialog(dirsInZip.get(0));
            } else {
                SimpleFormDialog.build()
                        .title(R.string.restore_archive)
                        .msg(R.string.restore_more_then_one_account_found)
                        .icon(R.drawable.ic_action_restore_archive)
                        .fields(
                                Input.spinner(DLG_DIR_ACCOUNTNAME, (ArrayList<String>) dirsInZip)
                                        .hint(R.string.select_account_name_restore_import)
                                        .required(true))
                        .neg(R.string.cancel)
                        .pos(R.string.ok)
                        .show(this, DLG_BACKUP_RESTORE_DIALOG_ACCOUNT);
            }

        } catch (IOException | RuntimeException e) {
            // An archive that cannot be read (revoked uri, broken zip) used to leave only a log
            // line: the carrier dialog stayed on screen, dimming the list with nothing to dismiss.
            Log.e(TAG, "RestoreArchive failed", e);
            SimpleDialog.build()
                    .title(R.string.restore_archive)
                    .msg(getString(R.string.restore_archive_failed, e.getLocalizedMessage()))
                    .icon(R.drawable.ic_action_restore_archive)
                    .show(this, DIALOG_RESTORE_ERROR);
        }
    }
    private INotesRestore mCallback;

    static public void CreateArchive(Activity activity, String accountname) {
        Log.d(TAG, "CreateArchive");
        String directory;
        String title;
        String basePath;
        Context context = ImapNotes3.getAppContext();

        if (accountname.isEmpty()) {
            // Only possible without an account scope: the archive then holds every account.
            directory = ImapNotes3.GetRootDir().toString();
            title = context.getString(R.string.app_name);
            basePath = "";
        } else {
            directory = ImapNotes3.GetAccountDir(accountname).toString();
            title = ImapNotes3.RemoveReservedChars(accountname);
            basePath = ImapNotes3.RemoveReservedChars(accountname) + "/";
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            LocalDateTime currentDateTime = LocalDateTime.now();
            DateTimeFormatter formatter = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss");
            title = title + "_" + currentDateTime.format(formatter);
        }

        if (!ZipUtils.checkPermissionStorage(context)) {
            ZipUtils.requestPermission(activity);
        }

        File extStorage = GetDocumentDir();
        boolean dirOK = true;
        if (!extStorage.exists()) {
            dirOK = extStorage.mkdir();
        }
        extStorage = new File(extStorage, Utilities.ApplicationName);
        if (!extStorage.exists()) {
            dirOK = extStorage.mkdir();
        }

       if(!dirOK)
          extStorage = GetDocumentDir();

        File outfile = new File(extStorage, title + ".zip");

        SimpleProgressDialog sd = new SimpleProgressDialog();
        BackupTask task = new BackupTask(directory,
                outfile.toString(),
                basePath,
                sd);
        task.execute();

        boolean cancelable = true;
        boolean autoDismiss = false;
        String msg = context.getResources().getString(R.string.create_archive) + outfile;
        sd.type(SimpleProgressDialog.Type.CIRCLE);
        sd.title(R.string.make_archive);
        sd.msg(msg);
        sd.task(task, cancelable, autoDismiss);
        sd.show((FragmentActivity) activity, PROGRESS_DIALOG_BACKUP);
    }

    private void SelectNotesDialog(String dir) {
        RestoreTask task = new RestoreTask(dir,
                allNotes,
                allMessages,
                allMessageDates,
                getZipUri());
        task.execute();

        boolean cancelable = true;
        boolean autoDismiss = true;
        Bundle extra = new Bundle();
        extra.putString(DLG_DIR_ACCOUNTNAME, dir);

        SimpleProgressDialog.buildBar()
                .extra(extra)
                .title(R.string.restore_archive)
                .msg(R.string.reading_archive_file)
                .task(task, cancelable, autoDismiss)
                .show(this, PROGRESS_DIALOG_RESTORE);
    }

    @Override
    public void onAttach(@NonNull Context context) {
        super.onAttach(context);

        try {
            mCallback = (INotesRestore) context;
        } catch (ClassCastException e) {
            Log.e(TAG, "Activity doesn't implement the INotesRestore interface");
        }
    }

    @Override
    public boolean onResult(@NonNull String dialogTag, int which, @NonNull Bundle bundle) {
        if (which == SimpleProgressDialog.COMPLETED) {
            if (dialogTag.equals(PROGRESS_DIALOG_RESTORE)) {
                if (allMessages.isEmpty()) {
                    SimpleDialog.build()
                            .title(R.string.restore_archive)
                            .msg(R.string.no_notes_in_file)
                            .show(this, DIALOG_RESTORE_NO_FILES);
                    return false;
                }
                String dir = bundle.getString(DLG_DIR_ACCOUNTNAME);

                FormElement<?, ?>[] formElements = new FormElement[(2 * allMessages.size()) + 1];
                int i = 0;
                formElements[i++] = Input.spinner(DLG_ACCOUNTNAME, (ArrayList<String>) getAccountList())
                        .hint(R.string.account_name_restore)
                        .required(true);

                int idx = 0;
                for (String file : allNotes) {

                    formElements[i++] = Check.box(file)
                            .label(allMessages.get(idx))
                            .check(false);

                    formElements[i++] = Hint.plain(allMessageDates.get(idx++));
                }
                Bundle extra = new Bundle();
                extra.putString(DLG_DIR_ACCOUNTNAME, dir);
                String msg = getResources().getString(R.string.select_notes_for_restore, dir);
                SimpleFormDialog.build()
                        //.fullscreen(true) //theme is broken
                        .title(R.string.restore_archive)
                        .msg(msg) // sometimes not shown
                        .icon(R.drawable.ic_action_restore_archive)
                        .fields(formElements)
                        .extra(extra)
                        .neg(R.string.cancel)
                        .neut(R.string.select_all_notes_for_restore)
                        .show(this, DLG_BACKUP_RESTORE_DIALOG);
                return true;
            } else if (dialogTag.equals(PROGRESS_DIALOG_BACKUP)) {
                return true;
            }
        }
        if (which == BUTTON_NEGATIVE) {
            // Cancelled anywhere in the flow: it is over, and the carrier dialog must go with
            // it, otherwise its dim stays on the list until the user taps outside (review 2026-12-28).
            dismissAllowingStateLoss();
            return false;
        }
        switch (dialogTag) {
            case DIALOG_RESTORE_ERROR:
            case DIALOG_RESTORE_NO_FILES: {
                // Last dialog of a flow that produced nothing.
                dismissAllowingStateLoss();
                break;
            }
            case PROGRESS_DIALOG_RESTORE: {
                // Cancel or back on the reading progress bar (which is neither COMPLETED nor
                // NEGATIVE) ends the flow too.
                dismissAllowingStateLoss();
                break;
            }
            case DLG_BACKUP_RESTORE_DIALOG_ACCOUNT: {
                if (which == BUTTON_POSITIVE) {
                    String dir = bundle.getString(DLG_DIR_ACCOUNTNAME);
                    SelectNotesDialog(dir);
                } else {
                    dismissAllowingStateLoss();
                }
                break;
            }
            case DLG_BACKUP_RESTORE_DIALOG: {
                if (which != BUTTON_POSITIVE && which != BUTTON_NEUTRAL) {
                    // Back press or external dismissal: import nothing, just close the flow.
                    dismissAllowingStateLoss();
                    break;
                }
                String accountName = bundle.getString(DLG_ACCOUNTNAME);
                String dir = bundle.getString(DLG_DIR_ACCOUNTNAME);
                // The ticks come from the result bundle, not from the in-memory note list: after
                // a configuration change this instance is re-created and its list is empty, while
                // the form dialog has kept its fields in its own arguments.
                ArrayList<Uri> messageUris = new ArrayList<>();
                String destDirectory = getAppContext().getCacheDir().toString() + "/Import/" + dir + "/";
                for (String key : bundle.keySet()) {
                    if (!(bundle.get(key) instanceof Boolean)) continue;
                    if (bundle.getBoolean(key) || which == BUTTON_NEUTRAL) {
                        messageUris.add(Uri.fromFile(new File(destDirectory + key)));
                    }
                }
                if (!messageUris.isEmpty() && mCallback != null) {
                    mCallback.onSelectedData(messageUris, accountName);
                } else if (messageUris.isEmpty()) {
                    Log.w(TAG, "onResult: nothing selected (or state lost) - nothing restored");
                }
                // Handing the notes to the activity ends the flow.
                dismissAllowingStateLoss();
                break;
            }
        }
        return false;
    }

    public interface INotesRestore {
        void onSelectedData(ArrayList<Uri> messageUris, String accountName);
    }

    static class RestoreTask extends SimpleProgressTask<Void, Integer, Integer> {
        private final List<String> allNotes;
        private final List<String> allMessages;
        private final List<String> allMessageDates;
        String dir;
        Uri uri;

        public RestoreTask(String dir,
                           List<String> allNotes,
                           List<String> allMessages,
                           List<String> allMessagesDate,
                           Uri uri) {
            this.dir = dir;
            this.uri = uri;
            this.allNotes = allNotes;
            this.allMessages = allMessages;
            this.allMessageDates = allMessagesDate;

        }

        @Override
        protected Integer doInBackground(Void... voids) {
            List<String> allNotesTmp;
            try {
                allNotesTmp = ZipUtils.listFilesInDirectory(getAppContext(), uri, dir);
            } catch (IOException e) {
                Log.e(TAG, "listFilesInDirectory failed", e);
                return null;
            }
            String destDirectory = getAppContext().getCacheDir().toString() + "/Import/" + dir + "/";
            int i = 0;
            for (String file : allNotesTmp) {
                publishProgress(i, allNotesTmp.size());
                if (isCancelled()) return null;
                Message message;
                String subject = "";
                String date = "";
                try {
                    message = SyncUtils.ReadMailFromFile(new File(ZipUtils.extractFile(getAppContext(), uri, file, destDirectory)));
                    if (message == null) {
                        Exception e = new Exception("File could not be extracted");
                        throw new RuntimeException(e);
                    } else {
                        // The same title decoding as everywhere else, so the list of the archive
                        // shows what the notes will be called after the restore.
                        String decoded = HtmlNote.GetSubjectAsTitle(message);
                        subject = decoded == null ? "" : decoded;
                        date = DateFormat.getDateTimeInstance().format(message.getSentDate());
                    }
                } catch (Exception e) {
                    if (subject.isEmpty())
                        subject = "Error reading: " + file + " - " + e.getLocalizedMessage();
                    date = "";
                    Log.e(TAG, subject, e);
                } finally {
                    allNotes.add(file);
                    allMessages.add(subject);
                    allMessageDates.add(date);
                }
                i++;
            }
            return null;
        }
    }

    static class BackupTask extends SimpleProgressTask<Void, Integer, Integer> {
        private final String directory;
        private final String outfile;
        private final String basePath;
        private final SimpleProgressDialog sd;

        public BackupTask(String directory,
                          String outfile,
                          String basePath,
                          SimpleProgressDialog sd) {
            this.directory = directory;
            this.outfile = outfile;
            this.basePath = basePath;
            this.sd = sd;
        }

        @Override
        protected Integer doInBackground(Void... voids) {
            sd.updateInfoText(getAppContext().getResources().getString(R.string.archiving));
            try {
                ZipUtils.zipDirectory(directory, outfile, basePath);
                sd.updateInfoText(getAppContext().getResources().getString(R.string.success));
                return 1;
            } catch (IOException e) {
                sd.updateInfoText(getAppContext().getResources().getString(R.string.failed) + e.getLocalizedMessage());
                Log.e(TAG, "zipDirectory failed", e);
            }
            return -1;
        }

        @Override
        protected void onPostExecute(Integer result) {
            super.onPostExecute(result);
        }

    }

}
