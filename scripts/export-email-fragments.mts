/** Export the conditional fragments from the Frontend e-mail kit during sync. */
import { mkdir, writeFile } from 'node:fs/promises';
import path from 'node:path';
import { pathToFileURL } from 'node:url';

const [frontend, output] = process.argv.slice(2);
if (!frontend || !output) {
	throw new Error('Usage: export-email-fragments.mts FRONTEND OUTPUT');
}

const kit = path.join(frontend, 'src/emails/kit');
const molecules = await import(pathToFileURL(path.join(kit, 'emailMolecules.ts')).href);
const tokens = await import(pathToFileURL(path.join(kit, 'emailTokens.ts')).href);
const atoms = await import(pathToFileURL(path.join(kit, 'emailAtoms.ts')).href);
const fragments: Record<string, string> = {
	'cta.html': molecules.emailCallToAction(
		{ href: '{{actionUrl}}', label: '{{actionLabel}}', fallbackHint: '{{fallbackHint}}' },
		tokens.emailDefaultBrand
	),
	'cta.txt': '{{actionLabel}}:\n{{actionUrl}}',
	'assurance.html': molecules.emailAssurance('{{assurance}}'),
	'assurance.txt': '-'.repeat(64) + '\n{{assurance}}',
	// FE#2500: one counsellor per row of the yearly absence check; UserService fills and
	// escapes the values.
	'absence-row.html': atoms.emailListRowMarkup(['{{counsellorName}}', '{{absentSince}}'], {
		href: '{{counsellorUrl}}'
	}),
	'absence-row.txt': '- {{counsellorName}}, {{absentSince}}: {{counsellorUrl}}'
};

// US#1029: the data-protection notice for an invitation, one file per language, from the
// same copy the kit renders into `konto-einrichten`. UserService inserts it into the
// `{{dataNoticeBlock}}` slot of `einladung-freitext` only when the mail is an invitation.
const content = await import(
	/* @vite-ignore */ pathToFileURL(path.join(frontend, 'src/emails/index.ts')).href
);
for (const [tone, mails] of Object.entries(content.EMAIL_CONTENT) as [string, any][]) {
	const notice = mails['einladung-freitext']?.dataNotice;
	if (!notice) {
		throw new Error(`einladung-freitext has no dataNotice for ${tone} (US#1029)`);
	}
	fragments[`data-notice.${tone}.html`] = molecules.emailDataNotice(notice);
	fragments[`data-notice.${tone}.txt`] = molecules.emailDataNoticeText(notice);
}

await mkdir(output, { recursive: true });
for (const [name, value] of Object.entries(fragments)) {
	await writeFile(path.join(output, name), value);
}
