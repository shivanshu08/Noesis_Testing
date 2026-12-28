import { Component, input } from '@angular/core';
import { ScenarioValidationIssue } from '../../models/interfaces';

@Component({
  selector: 'app-validation-issues',
  template: `
    @if (issues().length) {
      <section class="issues" aria-label="Validation errors" role="status">
        <strong>Fix {{ issues().length === 1 ? 'this error' : issues().length + ' errors' }} before running</strong>
        <ul>
          @for (issue of issues(); track $index) {
            <li><span>{{ issue.file }}@if (issue.line) { (line {{ issue.line }}) }</span><br>{{ issue.message }}</li>
          }
        </ul>
      </section>
    }
  `,
  styles: `
    .issues { margin-block: .75rem; padding: .85rem 1rem; border: 1px solid var(--p-content-border-color); border-inline-start: .25rem solid var(--p-red-500); border-radius: .5rem; color: var(--p-text-color); background: var(--p-content-background); }
    ul { max-height: 14rem; overflow: auto; margin: .5rem 0 0; padding-inline-start: 1.25rem; }
    li { margin-block: .35rem; overflow-wrap: anywhere; }
    li span { font-weight: 600; }
  `,
})
export class ValidationIssues {
  readonly issues = input.required<ScenarioValidationIssue[]>();
}
